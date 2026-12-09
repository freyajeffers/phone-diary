# Changelog

Phone Diary is a self-hosted parental-controls and activity diary: an Android app on
the child's phone, a Supabase backend, and a parent portal you run yourself. This file
records what changed, in plain language first and with the technical detail after, so
a parent can see what they are getting and a developer can see what moved.

Format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/); versions
follow [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

---

## [Unreleased]

### Added

- **A tablet, an unfolded foldable and a phone with no SIM now say what they are.** Phone Diary was written for one shape of device — a phone with a single window and a SIM — and three of the assumptions that came with it were silent failures. A tablet or an unfolded foldable drew a phone's page in the middle of a large screen and put one card per row across it; a Wi-Fi tablet showed no call or SMS rows, and a parent could not tell that gap from a permission somebody had switched off; and a limit could be escaped by splitting the screen, because the guard only counted the app that had focus while the other half stayed visible and free. All three are answered. The window is measured once, classified into Material 3's width buckets, and the page widens from 600dp to 720dp at the 840dp boundary while card walls start holding two; the phone reports its form factor, its SIM capability, whether it has a hinge, how many people can sign in, and what backs its Keystore; and the guard now counts and enforces every pane on screen, not only the focused one. **Technical:** `core-ui/.../ui/PdWindowSizeClass.kt` (five buckets, `pdCardColumns`, `LocalPdWindowSizeClass`, `PdCardColumns` as a `FlowRow` whose `maxItemsInEachRow` comes from the window), `ResponsiveLayout.kt` (`PdWideReadableWidth = 720.dp`, `pdPageWidth(available, sizeClass)`, the frame provides the bucket), `device/DeviceCapabilities.kt` (pure `describe`/`formFactorFor`/`isVirtual`, plus `read` over `PackageManager`, `UserManager` and the display metrics), `device/FoldPosture.kt` (`WindowInfoTracker` collected with a 500ms settle and `conflate()`, stored by `FoldPostureStore` because a worker has no window to measure), `feature-guard/.../VisibleWindows.kt` and `SidePanes.kt` with `AppGuardService` delegating the pane bookkeeping, and `android:accessibilityFlags="flagRetrieveInteractiveWindows"` — without it `getWindowsOnAllDisplays()` answers with nothing. The tablet is now a captured width in the Roborazzi matrix (20 new goldens, the 60 phone goldens unchanged) and `AdaptiveCardWallTest` measures the two cards' bounds rather than trusting a screenshot.

### Fixed

- **CodeQL now compiles every Android module before Kotlin analysis.** The security workflow previously compiled only `:app:compileDebugKotlin`, leaving the five library modules outside the CodeQL build and causing the analyzer to fail with “no source code seen during build.” It now performs a clean, uncached `:app:assembleDebug` build with configuration caching disabled, which compiles the app and all library dependencies while guaranteeing CodeQL observes fresh compiler executions.


- **A family deletion no longer fails on a table no migration creates.** The purge counted and deleted `provisioning_tokens` unconditionally, but that table is referenced by enrollment code issuance and created by no migration in this checkout — it existed only in databases built from an older branch. On a fresh database the purge failed and the family stayed `pending_deletion` forever, invisible in the portal. The purge now skips any counted or referenced table that is absent, and pgTAP `59` has a regression case that renames `push_endpoints` away and asserts the purge still completes and reports it as absent.

- **A family can now be deleted, and what is left is a signed receipt rather than a promise.** The portal has known the words `pending_deletion` and `deleted` since its first release and had no way to produce either: a parent could not ask, and a deletion that did run would have failed halfway — the audit log and the chain head refuse deletes, and the archive row table was created `like device_events`, which copies no foreign keys, so the oldest entries would have survived the erase. Deleting a family is now a request and a job. The owner types the family's own name (two households can share a word; only the name says which) and the family stops being live at that moment: every phone is revoked and queued commands are cancelled, so a handset cannot sync one more screenshot into a family that is being erased. Within minutes a scheduled job counts what it is about to remove, verifies the family's audit chain, signs a receipt that names no one — counts, chain head and timestamps, tied to a one-way fingerprint rather than the family id — and deletes the rows in the order the foreign keys demand. The receipt is the deliverable: the owner is given its address at request time, it verifies later without the family and without a session, and it is signed with a key that exists only on the host, so a receipt cannot be quietly re-cut to say something else. The page is honest about the one thing it does not do: the diary on the phone is that phone's own encrypted copy and stays until the app is cleared on the device. **Technical:** `20261208091000_verifiable_family_deletion.sql` (`deletion_jobs`, `deletion_receipts`, `pd_deletion_receipt_key`, `pd_deletion_name_matches`, `pd_audit_delete_guard`, `rpc_request_family_deletion_v1`, `rpc_family_deletion_status_v1`, `process_family_deletion_v1`, `job_process_deletions_v1` on a five-minute `pg_cron` slot, `rpc_deletion_receipt_v1`); the append-only trigger is split so updates still always fail and a delete passes only when the transaction declared this family *and* a job for it is `running` — either alone is refused, and pgTAP `59` asserts the refusal before it asserts the erase; the purge deletes `audit_log`, `family_chain`, `archived_device_events`, `device_events`, `provisioning_tokens` and `enrollment_sessions` explicitly and then lets the family row cascade, and removes a device identity that existed only for this family while leaving any real account alone; `portal/src/routes/deletion.js` (`POST /f/:familyId/delete`, `GET /deletion-receipt/:code`, HTML and `?format=json`), `portal/src/views/pages-deletion.js`, `portal/test/family-deletion.test.mjs`, and eleven new end-to-end assertions in `portal/test/e2e.sh`. A host without `app.deletion_receipt_key` refuses the request before marking anything and answers `503` on a stored receipt rather than calling an unverifiable one valid.
- **Opening the diary or downloading an export now leaves a mark in the family's own audit chain.** Both were readable without a trace, which made the chain a record of every change and of no look. Each read appends `READ_SENSITIVE_DATA` with the category, the row count and, for a windowed read, the window — never a word of the content, because the writer has no parameter that could carry one. If the entry cannot be written, the page is not served: a read that cannot be audited is exactly the read that must not happen quietly. **Technical:** `20261208090000_sensitive_read_auditing.sql` (`pd_sensitive_read_categories`, `rpc_log_sensitive_read_v1` with a closed category list and bounded counts, execute granted to `authenticated` only); `logSensitiveRead` in `portal/src/lib/queries.js` throws, and `/diary` and `/export` answer `503` on failure (`AUDIT_UNAVAILABLE` for the export); pgTAP `60` pins the shape — five scalar arguments and no jsonb among them — the bounds, the outsider refusal and the chain's continued verification; `portal/test/sensitive-read.test.mjs` and two end-to-end checks prove the entry is written before the content leaves.

- **A phone with no signal can still hand its diary over, and still receive its limits — as one encrypted file.** Recording never depended on a connection; telling anyone did. A phone that is out of data, out of credit, or simply out of coverage now writes its unsent queue to a **bundle**: one file, encrypted with a passphrase a parent types on the phone and on the portal, that anybody can carry — a USB cable, a camera roll, a chat app — without being able to read it. The parent uploads it on the phone's page and the entries land in the diary under the same rules a normal upload obeys: text the phone has not opted to share is dropped, a blocked app is not stored, locations are coarsened without precise-location consent, and the hourly budget still applies. The other direction works the same way and matters more when a limit has to change *now*: the portal downloads the phone's latest signed policy as a file, and the phone verifies it — hash, Ed25519 signature, pinned key, monotonic revision — exactly as it verifies one that arrived over HTTPS. A file is not a more trustworthy transport than a network, so the offline path is not a weaker one. An export never empties the queue: a file copied but never delivered must not cost the child their diary. **Technical:** the container is `"PDSN" | version | mode | iterations | salt(16) | iv(12) | AES-256-GCM` with PBKDF2-HMAC-SHA256 (200 000 iterations) and the header as associated data, so an edited iteration count fails the tag instead of weakening the key; `android/.../sneakernet/` (`SneakernetFormat`, `SneakernetBundle`, `SneakernetPolicy`, `SneakernetTransfer`) and `portal/src/lib/sneakernet.js` are two implementations of one format, held together by `android/app/src/test/resources/sneakernet-parity-vectors.json`, which both test suites seal and open; the decision about a policy moved into `data/PolicyAcceptance.kt`, which `PolicyApplier` (network) and `SneakernetPolicy` (file) both call, so the two cannot drift; `rpc_import_sneakernet_events_v1` is a parent-authenticated wrapper over `ingest_events_for_device`, the ingest core extracted out of `rpc_ingest_events_v1`, and `rpc_sneakernet_policy_v1` returns `body::text` so the signed bytes are computed in SQL rather than re-serialised in JavaScript; the phone's own card is `screens/SneakernetSection.kt` and the portal's is `views/sneakernet.js`; `tools/sneakernet-bundle.mjs` stands in for the phone in the end-to-end test, which downloads a policy bundle, opens it, imports an events bundle, and proves a bundle for another phone and a wrong passphrase are both refused.
- **The free tier's 500 MB is now a wall with alarms on it, and a silent phone becomes something a parent can see and answer.** The published ceiling — about 27 phones at 500 MB — assumed each phone holds at most 2,000 recent events, and nothing enforced that: retention only removed events by age, so a busy phone could hold sixteen times the modelled rows, and the number in the documentation was unreachable in practice. Three limits close the gap. Each phone now keeps its **newest 2,000 live events**, older ones moved to the archive where the diary, search and digests still read them; a phone that tries to upload more than **2,000 events in a rolling hour** is refused with `PT429` and keeps its queue, so a runaway producer slows itself down instead of filling the household's database; and the four hot tables vacuum far sooner after deleting than the 20% default. Above that, a **storage circuit breaker** measures the database twice an hour and raises one operator alert at **75%**, deletes archived history past 90 days in bounded batches at **85%**, and at **95%** tightens the archive horizon to 30 days, drops the archived vectors (the largest per-row cost) and offloads expired live events immediately — never touching the audit log, policies, signing keys or the phones themselves. A **phone that stops checking in** now produces an alert row rather than a sentence computed while a page happened to be open: one open alert per phone, deduplicated, resolved by itself when the phone speaks again, acknowledgeable by a parent (idempotent, and audited), and suppressed when the last thing the phone said was that it was at 5% or less. And because a scheduled job that quietly stops is exactly the failure an alert system cannot see by itself, every scheduled job now records each run and its failure, and a quarter-hourly check raises `JOB_STALE` when one is three cadences late. `tools/ops/status.sh` prints the whole picture in one read-only transaction. **Technical:** `20261207120000_job_runs_and_ops_alerts.sql` (`job_runs`, `ops_alerts`, `job_run_record`, `job_run_v1`, `job_check_job_liveness_v1`, and `pd_retention` re-pointed at the wrapper), `20261207121000_event_buffer_guardrails.sql` (`job_offload_excess_v1`, `job_retention_v1` extended, `rpc_ingest_events_v1` hourly budget read from `received_at` and configurable through `app.hourly_event_budget`, autovacuum `scale_factor = 0.05`), `20261207122000_device_silence_alerts.sql` (`alerts` with a partial unique index on the open state, `rpc_ack_alert_v1`, `job_check_device_heartbeats_v1`, `app.device_silent_after_seconds` clamped to ≥1 h, and `battery_pct` added to the `rpc_update_device_info_v1` whitelist with its later `device_owner_*` fields preserved), `20261207123000_storage_circuit_breaker.sql` (bands driven by an optional byte argument so every boundary is testable without filling the disk, `app.storage_budget_bytes`/`app.archive_shed_days`/`app.archive_critical_days`); `DeviceInfo.collect` reads the sticky battery broadcast through a pure `batteryPercent(level, scale)` that is unit-tested; pgTAP `54`–`57` add 73 assertions (581 total) and `supabase/types/database.ts` gains the three tables and nine functions; `20261207124000_job_runs_flush_push.sql` puts the push flush — the one job that predates this card — through the same wrapper, so `JOB_STALE:flush_push` is raised after three missed minutes.
- **A new phone can prove it is a real handset, and the server remembers how strong that proof was.** Enrollment used to accept any phone that knew a pairing code and could generate a key: an emulator, a repackaged APK or a rooted handset enrolled exactly like a child's own phone, and nothing recorded the difference. Pairing now asks the portal for a one-time challenge, has the phone's security chip create a key *with that challenge*, and sends the certificate chain Android's keymaster signs in reply. The portal checks the chain up to Google's published Android attestation roots, reads the attested security level (StrongBox, TEE or software), the verified-boot state and the package name, and returns a short-lived signed token; enrollment records the level and a redacted verdict beside the device. The challenge is the part that matters: a chain copied from a real phone answers a challenge it never saw, so it proves nothing. A phone that *cannot* attest — an emulator, a vendor that disabled keymaster attestation, a build with no portal URL — still pairs, and is recorded as unattested instead of being locked out; a deployment that wants to refuse those sets `app.attestation_required` to `on`. **Technical:** `security/KeyAttestation.kt` generates an EC P-256 `PURPOSE_SIGN` key with `setAttestationChallenge` (StrongBox first, TEE fallback, `setAttestationIds` dropped on the attempt after the one that fails with it) and returns the chain as PEM; `data/AttestationClient.kt` is two `HttpURLConnection` JSON calls behind an `AttestationTransport` seam, and `pairing/AttestationEnroller.kt` treats every failure as "enroll unattested" so attestation can never break pairing; `PORTAL_URL` arrives as `-PpdPortalUrl` and is blank by default; `rpc_enroll_device_v1` gained a sixth defaulted argument `p_attestation_token`, verifies `pda1.<payload>.<hmac>` with `extensions.hmac` against `app.attestation_secret`, checks expiry and the attested package, sets `devices.attestation_level`, and writes a redacted `device_attestations` row (no chain, no challenge, no serial); `app.attestation_required` stays off unless an operator turns it on, because every released APK and every Waydroid device would otherwise stop pairing the moment the migration ran.
- **The attestation decoder is real now: it reads what keymaster actually writes, against anchors that are pinned.** `tools/attest/verify.mjs` was a prototype over an OpenSSL chain — it found the extension by searching the DER for the OID and read one integer out of it. The verification lives in `portal/src/lib/attest.js` and is imported by the CLI, so the chain an operator checks by hand and the chain the server accepts are one implementation: a bounds-checked DER reader (including the high-tag-number form that every `[502]`/`[600]` field uses), the full `KeyDescription` and both `AuthorizationList`s with `RootOfTrust` and the nested DER inside `attestationApplicationId`, chain walking that accepts a chain with or without its root but only to a pinned anchor, and a verdict with stable reason codes. Both Google anchors are pinned by SubjectPublicKeyInfo digest, so re-encoding a certificate does not matter and rotation means adding a digest. Per §19.3 a chain that verifies but cannot be decoded is accepted as `security_level = 'unknown'` rather than refused, and an unlocked bootloader is recorded instead of denied. `tools/attest/synthetic-chain.mjs` builds chains to the schema in memory (Node cannot mint certificates), which is how the twenty-five module tests and seven route tests make each rejection come from exactly one difference.

### Security

- **Every GitHub Actions workflow now pins its actions to a commit and declares the token's permissions.** The bump to new major versions kept the tags mutable, which is the supply-chain gap the pin is for, so each reference is a full SHA with the version in a trailing comment (Dependabot still updates them), and `ci.yml` states `permissions: contents: read` instead of inheriting the repository default.
- **Seven static-analysis findings were fixed rather than dismissed.** The paused-limits notification wrapped an implicit intent in a `PendingIntent` (`java/android/implicit-pendingintents`): any installed app answering `ACTION_ACCESSIBILITY_SETTINGS` could claim the tap target, so the target is now resolved to the package that actually handles it, and a notice with no resolver gets no tap target at all. The other six were in test helpers — tag-stripping filters that understood one spelling of a tag (`js/bad-tag-filter`), a partial regex escape and a substring origin check (`js/incomplete-sanitization`, `js/incomplete-url-substring-sanitization`), tag removal a nested tag could survive (`js/incomplete-multi-character-sanitization`), and an unanchored `https?://` lookahead (`js/regex/missing-regexp-anchor`). Fixture input is not a reason to keep a pattern that is wrong: stripping and comment removal now scan by index, tag removal repeats until the string stops changing, `escapeRegExp` escapes every metacharacter, icon assets are checked by extracting each URL against an explicit allowlist, and the CORS default is asserted as an exact origin set.

### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **The page that says it updates itself is now the page that does it, and the portal is checked to work with scripts switched off.** The device page shipped *"Live data refresh is active while this page is visible."* inside the HTML the server sent, which was false in every browser with JavaScript off: nothing on that page would ever refresh, so the one line describing the behaviour was the one thing that could not be true. The sentence now belongs to `PORTAL_REFRESH_JS`, which unhides an empty status region and announces itself only after it has found the page's opt-in marker; the server sends a `<noscript>` line instead — *This page does not update itself. Reload it to see the latest check-in.* The refresh is formally opt-in: one helper (`portal/src/views/live-refresh.js`) produces both the `data-refresh-url` marker and the `<script>` tag from a single URL, so a page can never carry one without the other, and the only regions a script may write are marked `data-enhance-only` — the live status line and the passkey/OAuth error boxes. **Technical:** `device-refresh.js` returns on its first line without the marker, writes to nothing but `[data-refresh-status]`, and every other element it touches comes from the `/live` fragment; `[hidden] { display: none }` is now stated in the `reset` layer so a later rule cannot make an empty claim visible. Two gates keep it that way. `portal/test/zero-js-contract.test.mjs` reads the markup and the asset (opt-in pairing, hidden-or-empty enhancement regions, non-empty refresh targets, the script's whole selector list). `portal/test/nojs/zero-js-parity.test.mjs` renders every portal page in Chromium twice — `setJavaScriptEnabled(false)`, then on — and fails when the no-script page cannot stand alone (heading, control, CSRF, refresh targets, no false liveness claim) or when scripts on remove, rewrite or supply text outside a `data-enhance-only` region; two control pages (content written by a script, content removed by one) must each trip the check before any real page is allowed to pass. Both run in `tools/check-ci.sh` and the portal CI job.

- **A parent can now lift a block when the phone has no internet, and the code cannot be used for anything else.** Every control the portal offers needs the phone to reach the server, which is the one thing a blocked child cannot be relied on to have. The phone now holds a 32-byte break-glass seed of its own, kept wrapped by its Keystore key, and the server holds a copy sealed with a key that exists only on the host (`app.breakglass_kek`); with no key configured the feature refuses rather than storing anything unsealed. A parent picks one action in the portal — 30 extra minutes, a 15-minute pause, letting the blocked app open, or (owners only) removing the phone — and is shown eight digits that last about thirty seconds. The digits are an RFC 6238 code over an HKDF subkey derived per action, so a pause code cannot spend as a bonus code, and the phone checks them itself with the clock it already trusts: no network, one step of drift either way, a spent step refused as a replay, and a lockout after three, five and eight wrong tries. Every request is in the family's audit chain, and the block screen, both provisioning screens and the main activity now refuse touches that arrive while their window is obscured (`filterTouchesWhenObscured`) and hide other apps' overlays (`setHideOverlayWindows`), with the block and provisioning screens also marked `FLAG_SECURE` so a code or a QR cannot be screenshotted. **Technical:** `20261207130000_breakglass_totp.sql` (`device_breakglass_keys`, no client grant; `pd_hkdf_sha256`, `pd_totp_sha256`, `pd_breakglass_key`, `pd_breakglass_kek`, `rpc_register_breakglass_seed_v1`, `rpc_breakglass_status_v1`, `rpc_derive_breakglass_code_v1` with an audit-before-return and a 20-per-5-minutes limit read from those audit rows); `security/BreakGlass.kt` (pure HKDF + TOTP + the ±1-step/replay/lockout verifier) and `security/BreakGlassStore.kt` (Keystore-wrapped seed, per-scope last step, monotonic lockout, hourly retry); `data/BreakGlassRegistration.kt` runs once from the sync path and is throttled; `guard/BreakGlassEntry.kt` + `guard/BreakGlassRedeemer.kt` take the code on the block screen and apply the one effect it names (pause, bonus, release); `security/SecureWindow.kt` is the window hardening; `contracts/breakglass-vectors.json` is the one fixture the Kotlin test, the Node test and pgTAP `58` all reproduce, pinned to RFC 5869 and RFC 6238 vectors; `tools/verify-dpc-manifest.sh` gains DPC-08 (`HIDE_OVERLAY_WINDOWS`) with a negative control.
### Fixed

- **One event the server could never accept no longer stops the whole diary — and no longer looks like a family that removed the phone.** `rpc_ingest_events_v1` parses its batch with `jsonb_to_recordset`, so a single row whose `event_id` is not a UUID raises for the entire statement. The client read that `PT400` as "this phone is no longer in the family", recorded it, and returned success: the queue never moved again, nothing was uploaded, and the portal blamed nobody because there was nothing to see. A permanent batch refusal is now **bisected** until each queued event is either accepted on its own or known to be refused; the refused rows are dropped with a `SYNC_EVENT_DROPPED` line in the child's own receipt, and the survivors are re-sent in the same pass. A probe that fails transiently — `PT429`, a 5xx, a dropped connection — is not a verdict, so nothing is ever dropped because the network had a bad minute. **Technical:** `sync/PoisonPill.kt` is the bounded search (`Answer.ACCEPTED | REJECTED | UNKNOWN`, 32 probes, original order preserved); `EventStore.quarantine` deletes the named rows (the queue's prefix-only drain could not reach a bad event in the middle) and writes the receipt; `ApiError.syncAction` maps `VALIDATION_FAILED`/`POLICY_INVALID` to `RETRY_LATER` instead of `SURFACE_TO_USER`, which is what made a malformed row read as a revoked device.
- **A deployment with no attestation secret now says so instead of answering an empty success.** When `PORTAL_ATTESTATION_SECRET` is unset — the configuration every released build and every Waydroid device pairs in — `POST /attest/challenge` and `POST /attest` wrote their 503 inside a helper and returned a boolean, so Hono had no response of its own and `@hono/node-server` answered an empty `200`. A phone read "no challenge in the body" from a success status. Both endpoints now return a real `503 {"error":"attestation_not_configured"}`, and `portal/test/attest-unconfigured.test.mjs` pins the branch the route tests never covered because they set the secret at module load. **Technical:** `notConfigured()` in `portal/src/routes/attest.js` returns `c.json(..., 503)` and the handlers return it directly; found by `tools/check-ux.sh` running against an unconfigured portal, where the e2e contract is 200-or-503.

## [0.27.0] — 2026-12-07

### Added

- **A third party can now rebuild a released APK and prove it matches, because the build is checked twice on every push.** "Reproducible" was one bullet in the specification and nothing measured it. `tools/reproducible_build.py` copies the tracked tree into two independent directories — uncommitted edits included, untracked files not, which is what a `git clone` contains — builds the signed release APK in each with the same synthetic `versionCode`, `SOURCE_DATE_EPOCH`, `TZ=UTC` and no Gradle or configuration cache, and compares them. Comparing the *signed* files would fail every time and be right to: APK Signature Scheme v2 signs with RSASSA-PSS, whose salt is random, so two signatures over identical content always differ. The gate removes the APK Signing Block (rewriting the EOCD's central-directory offset, so the result is still a valid zipaligned APK) and compares the **unsigned** APKs byte for byte — the artifact someone rebuilding from the tag actually produces — then reports the signed digests beside it so the release record can carry both. When they differ, diffoscope is run on the stripped APKs and the first differing ZIP entries are named. **Technical:** two fresh trees rather than two builds in place because `org.gradle.caching=true` would let the second build compare graded output with itself; the work trees live outside `~/Projects` and the throwaway-key APK is moved out of `app/build/outputs/apk/release` as soon as it is built, so the F-Droid watcher can never publish a gate artifact; the key is a per-run 3072-bit RSA PKCS#12, never the release key; `--compare A B` compares any two artifacts without building (used by the unit tests, which prove the verdict bites on a changed entry, an added entry and a container-only difference); the existing JDK-25 environment does not matter because the gate resolves a native JDK 17 rather than the x86-64 one installed beside it, which only runs under emulation. `--diffoscope require` in CI resolves the tool before the builds — a missing one fails in seconds instead of after two release builds — and records its version with the verdict, a new `reproducible` job runs the gate on every push and pull request, and `tools/check-ci.sh` runs the same command locally.
- **The signed repository can be served from more than one place, and a mirror that has quietly gone stale is now a caught failure.** A mirror does not need to be trusted — `entry.jar` is signed, it names the index by digest, and the index names every APK by digest and signer — but it can be *stale*, which looks exactly like healthy. `deploy/fdroid-mirror.py` verifies the local repository first (entry.jar signature, index digest, every APK the index names), then publishes to any mix of a directory, an `rclone` remote (Cloudflare R2, S3, B2) and an orphan git branch (GitHub Pages) in an order where `entry.jar` is written last and is the commit point: a client reading it mid-sync gets the previous generation or the new one, never a signed index whose files are still in flight. Every published file is read back from the target and compared before the mirror is called healthy, and `check` walks the mirrors the way a client would, exiting zero when at least one serves a verifiable copy — that is the failover property, and it is tested against two local HTTP mirrors where one is down or corrupted. **Technical:** `sync` uses atomic per-file replacement for a directory, `rclone check --checksum --one-way` for a bucket (which re-reads the remote), and a clone-back of the pushed branch for Pages; the record of what was verified lands in `~/.local/state/phone-diary/mirrors.json`; targets live in `~/.config/phone-diary/mirrors.toml` (mode 0600, documented by `deploy/mirrors.example.toml`) because they name buckets and hosts; `deploy/fdroid-watcher.py` now calls the sync after a successful `fdroid update` and logs `MIRRORED` or `MIRROR-FAILED`, never letting a mirror take the watcher down; the config is parsed with `tomllib`, and the tests build a real JAR-signed fixture repository with `jarsigner`, a real bare git remote and rclone's local backend, so the verification path is exercised rather than mocked.

### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **The phone's diary is a database now, and it is encrypted at rest.** The queue of events waiting to upload, the signed policy being enforced, and the child's own receipt of what had been recorded lived in three JSON files in the app's private directory: readable by anything that could read the app's files, and rewritten whole on every append. They now live in one Room database that SQLCipher encrypts page by page, under a 32-byte key generated on the phone and wrapped by a non-exportable Keystore key — StrongBox where the hardware has it, the TEE otherwise. Copying `diary.db` off the phone yields ciphertext that cannot be opened anywhere else, and a Keystore wipe makes the app say it cannot open the store rather than quietly starting an empty one beside the old bytes. The three stores kept the signatures the rest of the app calls, so no screen, receiver or worker changed shape; the first open imports the old files inside one transaction and then overwrites each with random bytes and zeros before deleting it. **Technical:** `:core-data` gains a KSP-built Room schema (`events`, `policy`, `captures`, `meta`, version 1, exported to `core-data/schemas/`); `DiaryDatabase` is the single connection, opened with `SupportOpenHelperFactory` under a key from `DatabaseKeyVault` (wrapped in `noBackupFilesDir/pd_db_key.bin`, atomic write + fsync + rename), WAL on, `cipher_memory_security = ON` in the SQLCipher `postKey` hook, and `System.loadLibrary("sqlcipher")` made explicit because the AAR does not load it; `LegacyMigration` imports `events.json`/`policy.json`/`captures.json` and leaves an unparseable file in place instead of erasing it with its contents; `EventStore`, `PolicyStore` and `CaptureLog` are thin facades over DAOs, with the queue's cap and re-post replacement expressed as SQL rather than a whole-file rewrite; `BackupService` excludes the database key and the legacy JSON files from the app's own backup and wipes the store (and its key) before a restore writes anything. Room and SQLCipher are pinned in `android/gradle/verification-metadata.xml` in the same commit, and the JVM gate runs the whole stack over framework SQLite — SQLCipher's engine is a native Android binary — while `EncryptedDatabaseOnDeviceTest` proves on a handset that the file does not start with the plaintext SQLite header and that a wrong key cannot open it.

### Fixed

- **The x86_64 CI runner now has the same dependency lock as the ARM64 developer host.** Gradle's internal KSP classpath on the CI architecture resolves the `com.google.guava:guava-parent:33.2.1-jre` and `org.jetbrains.kotlinx:kotlinx-coroutines-bom:1.10.2` POMs even though the ARM64 path does not. Their SHA-256 values are now recorded in `android/gradle/verification-metadata.xml`, verified against both Maven Central endpoints; the ordinary Android and reproducible-release gates pass without the metadata-write flag.

## [0.26.0] — 2026-12-07

### Added

- **Every dependency the app is built from now has to be the one that was reviewed.** The build trusted whatever the repositories served for a version string: the same `1.13.0` could resolve to different bytes tomorrow, and nothing in the repository recorded which bytes produced a release. `android/gradle/verification-metadata.xml` now holds a SHA-256 for every JAR, AAR, POM and Gradle module file the build resolves — plugins, compiler tooling, lint, ktlint, detekt, Robolectric and the Compose runtime alike — and `gradle-wrapper.properties` pins the SHA-256 of the Gradle distribution zip itself, verified by hashing the downloaded archive rather than copying a published page. Gradle verifies whenever the file is present, so an artifact that is not in the lock fails the build with *"Checksum missing"* instead of being trusted. That failure is the point: adding or upgrading a dependency is a lockfile change in the same commit, and the run without `--write-verification-metadata` is what proves the lock is complete. **Technical:** generated with `--write-verification-metadata sha256` over the gate's own tasks (`ktlintCheck detekt lintDebug`, `:app:testDebugUnitTest`, `:app:assembleDebug`, `:app:assembleDebugAndroidTest`, `:app:verifyRoborazziDebug`, `:app:assembleRelease`), because test, Roborazzi, lint-tool and release artifacts live in configurations a plain `assembleDebug` never resolves; the procedure is in `android/README.md` and §20.3.
- **The compiled manifest is now a release gate, and it rejects a test-only build.** The Device Owner half of the product lives in manifest components, and the mistakes that break it — a receiver renamed by a manifest merge, a provisioning handler that lost its export or its `BIND_DEVICE_ADMIN` guard, an APK stamped `android:testOnly="true"` — are invisible in the source tree and obvious in the bytes. `tools/verify-dpc-manifest.sh` reads the APK with `aapt2` and `apksigner` and enforces seven facts (DPC-01–DPC-07): package identity, `PhoneDiaryAdmin` continuity (exported, guarded, device-admin metadata, `DEVICE_ADMIN_ENABLED`), both Android 12+ provisioning entry points (`GET_PROVISIONING_MODE`, `ADMIN_POLICY_COMPLIANCE`), no testOnly flag, minSdk 31/targetSdk 36, and the pinned release certificate on a non-debuggable APK. `tools/check-android.sh` and the Android CI job run it on the debug APK with `--allow-debug`, which skips only the signing pin — the testOnly rejection still runs, because a debug build is debuggable but must never be test-only — and `tools/build-release.sh` runs all seven on the signed artifact before the watcher can publish it. `tools/test-verify-dpc-manifest.sh` drives the whole script through stub aapt2/apksigner tools with twenty-one cases, so each rejection is proven rather than asserted.
### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **The phone app's one big file is now a lifecycle and a folder of screens.** `MainActivity.kt` was 1,057 lines holding the activity, the setup screen, the paired home and three cards inside it — one file where four things that change independently were stuck together. The activity is 157 lines again: the pairing link on a cold start, the notification-permission request, the foreground sync throttle, and the helper that names a phone before anyone renames it. The setup screen and the paired home (with the receipt, the name card and the diary-copy card inside it) live in `screens/OnboardingScreen.kt` and `screens/PairedScreen.kt`, and the composition root — which screen is showing, and the enrollment they both edit — is `screens/MainScreen.kt`, so the activity no longer holds a screen either.
- **The pairing action moved with the screen that calls it, and its signature did not move at all.** `pairDevice(context, toSend, consented)` is still three arguments and still does the same thing: enroll, store the app-level agreement, restore the session, report capabilities, clear the inventory fingerprint, and start the sync. Kotlin's `private` is file-scoped, so it had to go with `OnboardingScreen`; it is still private, still the same function, and the guardrail that names the three arguments is satisfied by the signature rather than by the line number.
- **Six tests that read a screen as text now read the file the screen lives in.** `OnboardingAccessibilityTest`, `ComposeSemanticsContractTest`, `ResponsiveLayoutTest`, `PhoneDiaryComponentsTest` and `BackupAccessibilityTest` were pinned to `MainActivity.kt` by design — they prove a heading is a heading and that the 48dp floor is on the control — so each assertion moved with its subject, and `BackupAccessibilityTest` gained a `pairedScreen()` fixture beside the one that still counts the activity's own functions. `TransferBackupFlowTest` needed no change: it already asserts the transfer flow is *not* in the activity. **Technical:** a script diffed every moved declaration against `HEAD` — all twelve (the two consent constants, the disclosure list, the privacy guarantee, `PairState`, both screens, `pairDevice`, the three cards and `defaultDeviceName`) are textually identical apart from whitespace; the composition root is the same statements with `applicationContext` reached through the composition instead of the activity. The 60-image Roborazzi matrix is the behavioural check and still compares every render.

## [0.25.0] — 2026-12-07

### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **The portal's page catalogue is a folder of pages, and its routes are grouped by what they are about.** `views.js` was 5,254 lines — nineteen page renderers, the entire stylesheet, and every sentence a redirect can carry — and `index.js` was 2,939 lines of routes; finding the device page meant searching for `export function devicePage`, and a change to a badge sat in the same file as a change to the diary. The renderers live in `portal/src/views/` now, one module per domain (frame, badges, copy, pairing, account, device, policy, stats, errors), with the stylesheet in `portal/src/styles/` split at its layer boundaries; `views.js` is a 34-line barrel that re-exports the same 42 names the routes and the tests already imported, so nothing outside moved. The routes follow the same rule: `index.js` is a 175-line composition root that owns the middleware order and the order routes are registered in — the request contract — with one line per route; the handlers live in `portal/src/routes/` by domain. The largest module is 394 lines. Nothing a parent sees changed, and that is measured rather than claimed: the assembled stylesheet hashes identically to the old one (67,087 characters, layer by layer), all forty pages in the accessibility fixture list render the same bytes apart from the two that print a relative time, and every one of the fifty-seven handler and middleware bodies was diffed against its original. **Technical:** the split is by source size, not by cascade meaning, so `styles/sheet.js` assembles `BASE_CSS`, `LAYOUT_CSS`, `COMPONENTS_A_CSS`, `COMPONENTS_B_CSS`, `UTILITIES_CSS` and `OVERRIDES_CSS` in layer order; each layer still appears exactly once, which `css-architecture.test.mjs` holds. A generated handler name must not shadow an imported helper (`getFamily` is both a route and a query — the route is `getFamilyPage`), and `static-assets.js` reads `node_modules/` and `public/` one directory further up. The tests that pin wiring as source read `portal/test/source-bundle.mjs` now: `bundle()` for an existence check, `route(path, method)` to resolve a registration to its handler wherever it lives, and `functionSource(name)` for a named export — so a page moved again is a change in one helper, not sixteen test files.

## [0.24.0] — 2026-12-07

### Added

- **The app moves only when a change needs explaining, and a reader who asked for stillness gets none.** Phone Diary is not an animated product, but three places did move: the consent check drawing on, an answer appearing under a button, a section filling in while it is read. Each of those now takes one of three lengths the plan names — 120ms for a direct answer to a press, 200ms for a surface arriving, 280ms for a section replacing itself — and nothing takes a fourth. Android's *Animator duration scale* is how a motion-sensitive person turns motion off system-wide, so the window resolves it once (`PdMotionProvider` in `AppSurface`) and publishes it as `LocalReducedMotion` and `LocalMotionScale`: a scale of zero collapses every token to zero, and the components whose animation is not a duration — the placeholder below — hold still instead of running a zero-length pulse. **Technical:** `ui/MotionTokens.kt` (tokens, `reducedMotion()`, `readAnimatorDurationScale()`, `PdMotionProvider`), the consent check reads `LocalMotionScale` instead of its own settings read, and `PdComponentMetrics.CHECK_DRAW_MILLIS` is gone in favour of `MotionTokens.FAST`.
- **A loading placeholder breathes slowly instead of sweeping a light across the page.** The familiar skeleton — a bright band travelling over grey bars — is the only thing moving on a screen whose whole message is "wait", and for a reader with a vestibular disorder it is the one thing they cannot look away from. `CalmSkeleton` draws the shape of the content in the theme's own surface colour and changes only its opacity, once every 1,600ms: no gradient, no sweep, no travel. A reader whose animator scale is zero gets a still block at the middle of the breath rather than the dim end (which reads as disabled) or nothing (which makes the layout jump when the content arrives). The bars are cleared from the accessibility tree and the group speaks one sentence (`label`) instead of six, and a line's height is in type units, so a 200% reader gets a 200% placeholder. It replaces the "Reading phone management state…" sentence that used to sit under a warning badge on the device-management card — a read that is still running is not a failure to verify, and the card no longer says it is.
- **Every page and every screen is photographed at five themes, three widths and 200% type, and a changed pixel fails the gate.** The Stage 1A gates read markup and measured contrast; none of them could see a layout that only breaks once the type is doubled or the palette is OLED. Two matrices close that: the portal's renders four layout archetypes (overview, device, policy, diary) at 5 themes x 3 widths (320, 360, 1200px), at 200% type in every theme and 100% in the light one, and compares them against 72 committed PNGs; the Android matrix renders the component kit and the block screen at 5 themes x 3 widths x 100%/200% font through Robolectric's native graphics and compares 60 more. Each capture is preceded by a measurement, because a golden accepted without being read is not a gate: the portal asserts the document does not scroll sideways, and the Android test walks the semantics tree and fails if any node's right edge passes the window's. **Technical:** `portal/playwright.config.mjs` + `portal/test/visual/` (fixtures served by the a11y harness with the clock pinned, Playwright's own pinned Chromium, zero pixel tolerance) and `PhoneDiaryVisualMatrixTest.kt` (Roborazzi 1.81, Robolectric 4.18 at API 35 — its SDK 36+ sandbox needs Java 21 and this toolchain is JDK 17). Both run as named layers in `tools/check-ci.sh` and as steps in `.github/workflows/ci.yml`; the Android step checks its own report, so a renamed class cannot pass without rendering.

- **One press signs out the other browsers, and every time on the session list names its exact moment.** The list of signed-in browsers had two ways to end a session and neither was the ordinary case: a row's button asks a parent to pick the browser they no longer trust out of a list, and *sign out everywhere* ends the session doing the signing. A parent who had lost a laptop therefore had to guess rows, or sign themselves out. *Sign out other sessions* is one press: it ends every live row except the one in the browser being held, and it is only drawn when there is another browser to end, because a control with nothing to act on reads as broken. The server-side operation takes the caller's own session id as the one to keep, so the safe bulk action can only subtract from the caller's rows — a session id belonging to someone else is not a way to keep that session alive. On the same page, each time was a phrase ("3 hours ago") with the exact moment only in a machine attribute: hovering one now shows the moment itself, in UTC, because the server renders the page and cannot know the reader's zone. **Technical:** `POST /account/sessions/end-others` → `rpc_portal_session_end_others_v1(uuid)` (security definer, `user_id = auth.uid()` plus `id is distinct from p_session`), with `?notice=sessions-ended` / `?notice=sessions-none` chosen from the RPC's own count; `timeElement()` writes `datetime` and `title` from the same value, and the title says UTC rather than pretending to be local.
- **Every page is held to four accessibility layers, two of them in a real browser.** The Stage 1A exit gate read markup as text, so it could see a missing `<label>` and it could not see a colour ratio, a target that is too small, or anything else that depends on the page being painted. The gate is four layers now: the offline audit; axe-core in Chromium against the WCAG 2.1 A/AA tags this repository pins, plus the device page in all five themes; Pa11y's own WCAG2AA pipeline over the same forty pages; and the Compose semantics contract for the Android half. The browser layers found the two defects above on their first run, which is the only evidence that matters for a gate. Each browser layer also audits a hand-made broken page and asserts that it reports it, so a green run also proves the runner works. A missing browser fails the step with an instruction rather than skipping the audit. **Technical:** `tools/check-ci.sh` names all four layers, the workflow runs them as steps, and the render list moved to `portal/test/a11y/pages.mjs` so no layer can audit a different set of pages. Pa11y is set to `levelCapWhenNeedsReview: "warning"`: axe's "incomplete" is a machine saying it could not tell (every chart label inside an inline SVG is reported that way), not a finding.
- **A chart can be read against the limits you set, and the diary opens with its week.** A chart of a child's week answers "how much" and never "compared to what": the screen-time bars had no line to measure against, and the app bars had no sign of the allowance each app was given. The stats page now draws the allowance as a dashed rule across the screen-time plot — the app limits added together, which is the most foreground time the limited apps can account for — and hatches the part of a bar that stands above it. That hatch is not an accusation: time in an app with no limit sits above the line legitimately, so the sentence under the chart says so in words, and a hatched bar with no sentence would be a rule a parent cannot check. The app chart compares each app against its own allowance **for the window it is showing** (a daily budget multiplied by the seven days, because comparing a week's total against one day's limit would hatch an app that never broke a rule) and states it in an *Allowed, this window* column, with *No limit* where the parent chose Unlimited. An app with no rule is never hatched: Unlimited is a decision, not a budget of zero. The diary page, which had no shape above its list, now opens with *This week* — one small bar per day, as tall as the day was busy, drawn from the stats RPC's own per-day counts rather than from the hundred-row activity feed, because the feed cannot see a day it did not reach. A day with nothing recorded is an outlined empty cell, not a short bar, so "nothing for Tuesday" cannot read as "almost nothing on Tuesday". Every chart's numbers are a `<details>` that starts **open** and prints open: a closed disclosure is removed from the accessibility tree in every browser, which would leave the drawing as the only copy of a number, and paper has no disclosure triangle.

### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **The phone app is six Gradle modules now, and the arrows only point one way.** The Android app was a single module, so *the guard may not depend on the setup screens* and *the design kit owns every colour* were sentences in review rather than facts the compiler checked — one import could put either back, and nothing would notice until a rewrite. The split is `:core-security` (key material, the Ed25519 policy verifier, the trusted clock), `:core-data` (the enrollment record, the policy and event stores, the API client, the sync envelope), `:core-ui` (palette, the five appearance modes, type and spacing scales, motion tokens, the component kit), `:feature-guard` (the accessibility service, the limits watchdog, the pause and bonus ledgers, the block screen), `:feature-admin` (the writes that exist only once a family makes this phone a Device Owner) and `:app` (screens, sync, push, backup, the self-updater, and the one class that starts the process). Nothing a parent or a child sees changed: the same 770 unit tests pass, the 60-image visual matrix still verifies pixel-for-pixel, and no route, manifest entry or resource was renamed. **Technical:** the five calls that pointed upward are now interfaces a lower module declares and `PhoneDiaryApplication.onCreate` fills in once — `guard.DeviceOwner` (suspend a package, put the accessibility switch back, reconcile after boot; implemented by `AdminDeviceOwnerActions`, the one class that knows both halves), `guard.Syncs` (the block screen's sync-now poll) and `guard.Updates` (the owner-only update schedule the boot receiver asks for) — and each holder answers *not an owner* / no-op until it is installed, which is what a phone that was never provisioned should do and what an accessibility service built by the platform sees before any activity runs. A library's `BuildConfig` is its own rather than the application's, so the backend a build was given is installed into `data.DiaryEnvironment`; `UpdateStatusLedger` and its store moved to `:core-data` because the administrator reads the updater's status and the updater reads the administrator's guard, and persisted state belongs below both; and `DeviceOwnerScheduleCoordinator` takes an `Activity` and resolves the launcher intent instead of naming `MainActivity`. `ModuleGraphTest` holds the result: it reads `settings.gradle.kts`, every module's dependency block, and every `com.jeffers.phonediary.*` import against the module that owns the package — its first run failed on its own ownership map missing `:core-data`'s `screen` package, which is the cheapest possible way to learn that a map of the graph has to be as complete as the graph. `tools/check-android.sh` and the CI Quality-gates step now run `ktlintCheck detekt lintDebug` *unqualified* so all six modules are formatted and analysed; the previous `:app:`-qualified names would have left five modules unchecked forever. On its first run that widening found three grants only the application's manifest had been providing — usage-stats reads in `:core-data`, the two notification posters in `:feature-guard`, and the network-state reads behind the Device Owner baselines — and each module now declares the permission its own code uses (the merger collapses the duplicates, so the installed manifest is unchanged).

- **The portal's transitions take one of three lengths, and a parent who asked for no motion gets the end state.** The stylesheet had a reduced-motion query but almost nothing to reduce: one rule now owns every interactive transition (`--motion-fast`, 120ms) and one animation fades a notice in (`--motion-base`, 200ms) — opacity only, because a slide is the part of motion a vestibular disorder reacts to. The third token (`--motion-slow`, 280ms) is declared for the next surface that needs it, and the reduced-motion block zeroes all three as well as keeping its universal `!important` rule, so a component that reads a token cannot keep its length. `portal/test/motion-tokens.test.mjs` holds the sheet to exactly one animation, to opacity-only frames, and to durations that come from the tokens rather than being typed at a rule.
- **The three account pages share one navigation.** Account, passkeys and sessions are one place — who you are, how you get in, and where you are signed in — and each page used to end at its own edge, so a parent reading the session list had to go back to the header to reach the passkey page. The same three links, in the same order, render from one `accountSubNav()`, and the only difference between the pages is `aria-current="page"` on the one being shown: a screen reader is told which page this is instead of relying on a visual highlight that a high-contrast theme or a reader never sees.
- **The diary's own renderers have their own file.** The zone badge, the week strip, the timeline, the search box with its chips and pager, and the snippet highlighter were the tail of a five-thousand-line page catalog; they live in `portal/src/lib/diary-view.js` now, taking the values they draw and returning markup, so the page module imports them instead of declaring them. `emptyState()` moved to `lib/empty-state.js` for the same reason and is still exported from `views.js` — importing it from there would have made the two view modules import each other. No page's output changed.

### Fixed

- **At 200% type the portal no longer scrolls sideways.** Doubling the reader's type doubles every `rem`, and three layouts had put a `rem` where a *width* was meant: a card grid asked for a 17rem track (544px at 200%), a facts grid asked for 15rem, and a phone table's label column asked for a fixed 6rem, which left the value column zero pixels wide on a 320px screen and pushed the buttons in it off the page. Each is capped by its container now (`minmax(min(17rem, 100%), 1fr)`), and the narrow-screen facts grid uses `minmax(0, 1fr)` rather than `1fr`, because a fraction's automatic minimum is its content's min-content and one unbreakable zone name (`America/Los_Angeles`) is wider than the phone. A labelled table cell becomes one column when the row is narrower than sixteen of its own type sizes — a container query in `em`, so nothing changes at 100% and the stacked card appears exactly when the two columns stop fitting — and unbreakable tokens (package ids, addresses, time zones) break inside their box rather than widening the page. The pairing QR square and the chip labels, which refused to shrink at all, now follow their column. Every one of these was found by the new visual matrix on its first run, which is the only evidence a gate needs.
- **A quiet sentence inside a warning was unreadable in the dark theme.** The second paragraph of a notice is drawn in the portal's quiet ink, and quiet ink is measured against the page and the card — not against the amber or sage wash a notice is painted on. In the dark theme that came to 4.22:1 on a warning and 4.26:1 on a success, both under the 4.5 a reader needs, on every warning the product shows. Each notice now states the ink measured for its own surface (the same tokens its matching badge uses) and its quiet sentence inherits it; the hierarchy is carried by the wash and the border, not by making the sentence too faint to read. **Technical:** the override has to live in the `utilities` layer beside `.meta`, because a cascade layer beats specificity and the same selector written beside the notice rule loses to it.
- **The sub-navigation was too small to hit.** Home, Limits, Stats — the links under a page's heading were 13px of text 10px apart, which WCAG 2.2 asks to be 24 by 24 CSS pixels or spaced far enough apart that a 24px circle around one touches nothing else. Each link is a 30px box now and the gap shrank by exactly what the padding added, so the row looks the same and a thumb lands on twice as much; measured in Chromium at 320px, still no sideways scroll.
- **A search hit was painted in a yellow nobody could see.** `<mark>` had no rule at all, so the browser's own yellow — about 1.2:1 against this page's background — was the whole highlight, and a match in a diary snippet was invisible to anyone who did not already know where to look. The wash is a token now, declared in all five modes and measured for both of the jobs a highlight has: the words on it are ordinary text (5.2–5.8:1 in the three light-bearing modes, 21:1 in the two high-contrast ones, which use reverse video because telling two tints apart is exactly what those themes are for), and the wash itself clears 1.4.11's 3:1 against both the page and the card it sits on. Forced colours re-draw it as the system's highlight pair, and print turns it into a rule under the word, because a browser drops backgrounds on paper.
- **A chart's table fits a phone, and its disclosure looks like one.** The chart tables were plain tables under a rule that scrolls wide tables sideways, so at 360px the *Allowed, this window* column was off-screen and the earlier ones were cut mid-word; they use the portal's existing card layout on a narrow screen now, each cell carrying its column's name. A caption inside a table that had become a block shrank to one word per line and is a block of its own now. The summary that folds a table away lost its disclosure marker the moment it became a flex row (browsers only draw that marker for `list-item`), so the one control on a chart read as a heading — it draws the same chevron the phone menu uses. And a value that is a sentence, like *Last event · 6 minutes ago (2026-12-06 22:37)*, wraps instead of being clipped by a `nowrap` table: a clipped timestamp is a time nobody can read.

## [0.23.0] — 2026-12-06

### Added

- **The diary says which clock it keeps, and a search can be taken apart one filter at a time.** A diary is made of words that only mean something in a time zone — *yesterday*, *10 minutes ago*, the date on a row — and the page never said whose: a parent in another zone reading their child's phone had no way to tell whether those times were the server's, theirs, or the phone's. The diary now carries the phone's own zone in a pill beside the heading, with the sentence that says whose clock it is, taken from the same `deviceTimezone()` the query's windows are measured against so the badge cannot claim a different clock from the one *yesterday* meant. The search box is a named `role="search"` landmark now, so a screen-reader user can jump straight to it from anywhere on a page that is mostly a timeline, and every narrowing filter is a chip under the box — *in Chat App ×*, *today ×* — whose × is a link to the same page without that one token. Removing a filter is a URL, not a script: it works from the keyboard, with the back button, in a new tab, and the other filters and the words stay exactly as typed, because the parser records the tokens each filter was spelled with rather than having the view rebuild a query. The chips hold the same 44px target floor as every other control, wrap instead of widening the page at 360px, and are hidden in print, where a removal link is not an action.

### Fixed

- **A quoted phrase stays one phrase, and a day is the phone's day.** The query was split on whitespace, so `"school run"` arrived as the two words `"school` and `run"` — an app whose label has a space in it could not be filtered at all (`in:"Chat App"`) — and the summary handed the quote characters back to the parent as though they were letters. The line is tokenized now: a quote at the head of a token, or after a prefix like `in:` or a leading `-`, keeps the phrase together, while an apostrophe inside a word stays an apostrophe so *Sam's* does not swallow the rest of the line; a quoted *"last week"* is searched for literally instead of becoming a date window. Every date filter was also read on the server's clock — `on:2026-12-01` meant midnight wherever the process ran, and the summary printed the UTC date of the midnight it built, which is the day before for every zone east of Greenwich, so a Tokyo parent who asked for one day was told about two. The windows are built from the phone's own midnights now and read back in the same zone, a calendar day is allowed to be 23 or 25 hours long across a clock change instead of being assumed to be 24, and a date the calendar does not have is reported as unknown rather than rolled into March.
- **An export says what it leaves out, before it is downloaded.** The two export links were bare anchors at the end of the stats page, and the file cannot explain its own gaps: the manifest hashes the body exactly as served, so a comment header would change the bytes `sha256sum` is asked to agree with, and the CSV column list is a contract shared byte-for-byte with the phone. *Export JSON* and *Export CSV* are `.button.secondary` controls at the 44px floor with three sentences a parent reads before downloading rather than discovering a blank cell — passwords are never read, a blocked app's events are absent rather than empty, and notification or screen text needs the child's consent — and the manifest carries a `redactions` object counting the screen captures whose text is not in the file, the one case where absence is provably withholding, since the phone drops an empty capture rather than storing it. A notification without text is deliberately *not* counted: it may simply have been empty, and a number on a guess is worse than saying so. While verifying the buttons it turned out `.button.secondary` had never had a rule — every pager, retry and error-recovery link was painted as the page's primary action — so the class now means what it says. A screen capture in the timeline is a quotation too: a rule down its side in the accent, a tinted surface, wrapping anywhere so a long string in a capture cannot push the page sideways, and a screen-only scroll box that print ignores so paper shows the capture whole.

## [0.22.0] — 2026-12-06

### Added

- **An update is a card above the diary, not a dialog in front of it.** The self-updater used to interrupt with a modal the moment it found a release: it covered whatever the child was reading, it could not be looked at again, and on a phone whose updater checks on every resume it was the first thing on screen. The offer is now a `PdCard` at the top of the page — version first, because that is the question, then the values the installer itself re-checks: the artifact's name, its size in the same decimal units the F-Droid page prints, its SHA-256, and the certificate digest it is signed by. *Not now* leaves the phone exactly as it was and the periodic checker keeps running, so declining is never the last chance. The installing and failed states are cards too: the button that was pressed carries the spinner and says which version is being verified, and a failure is a `PdCalloutBox` announced in its own tone with a *Dismiss* beside it. Nothing here is a dialog, so an update can never be the reason a child cannot open the diary.
- **A managed phone answers "how do I stop this" by saying who can.** Device management was a heading and a pile of loose lines; it is two cards now. The first is the status — the badge, the sentence, and the v0.5.8 lifecycle evidence (restrictions, uninstall block, suspended and hidden apps, focus allowlist, Private DNS, VPN, FRP accounts, hardening profile, affiliation, last update check) under one heading. The second is *Stopping management*, and it carries the guarded control: *Stop managing this phone* is drawn as the danger button it would be and pinned to `UnenrollGuard.AVAILABLE_LOCALLY`, a constant that is false for every phone, because the only path that removes management is the parent portal's signed, device-bound `unenroll_device_owner` command. The card says so, and the screen never reaches for the unenroller — a hidden control would read as a forgotten feature, and an enabled one would be a control the managed user could press.

### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **Moving a diary between phones is a file of its own, and the restore gate is where the choice is made.** The transfer flow was the largest thing in `MainActivity.kt`, which detekt caps at eleven functions; it lives in `ui/TransferBackupFlow.kt` now, and the activity is down to seven without losing a sentence or a call. With the move, the restore gate became one block: the code field (which now states the 48dp floor on itself rather than inheriting Material's default height), the sentence about what a code costs, and the merge choice — *Keep what is already on this phone* — on the row that carries the floor. The choice sits **above** the buttons now, so what an import will do to the phone is decided before the control that does it, and it says what it will cost; merging is a warning that interrupts, replacing is the calm default, and both come from one `importNotice` so the tone and the words cannot disagree. Export and import stay the pair that wraps at 200% font scale (`PdActionFlow`, 12dp/8dp), the destructive confirm is still `PdDangerButton` behind its own question, and the copy about what exporting clears is unchanged. `MainActivity.kt` no longer declares either composable, `BackupAccessibilityTest` asserts the move instead of promising it, and the transfer flow has its own test file (`TransferBackupFlowTest`) holding the import enablement, the merge tone, the gate's floor, the destructive reflow and the file's own function budget.
### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **A phone's own name is what confirms removing it or starting over.** Both actions asked for a word the page chose — `REMOVE`, `RESET` — and a word that fits every handset is a word a parent can type after opening the wrong disclosure on a page that lists two phones, which is exactly how the wrong diary gets erased. The confirmation now prints the phone's own name — *Type **Freya phone** to confirm* — and the route compares what arrived to that same string — the form is not the check. The comparison folds only what a phone keyboard adds and a parent does not mean: capitals, a space before the first letter, two spaces where the name has one, and the curly apostrophe an iPhone inserts into *Sam's phone*; the letters are compared exactly. **Stopping management still asks for `UNENROLL`**, because that string is signed into the offboarding payload the phone verifies (`v0.5.3`) — it is named once in `portal-controls.js`, and the form, the route and the tests read that one constant, so a future copy sweep cannot quietly rename the guard the phone already checks. A refused confirmation now comes back as a sentence on the page it came from (`?error=confirm-name` / `?error=confirm-reset`, "That is not this phone's name, so nothing was changed.") rather than the old redirect that carried no message at all, and a device row with no name falls back to the old word instead of asking a parent to type an empty string. The three Danger Zone disclosures were already siblings; what changed is that opening the erase one now makes a parent type the name of the phone they are actually erasing. Verified end to end on the local stack: a removal and a reset confirmed with anything but the name are refused and queue nothing, the page names the phone and keeps the `UNENROLL` label, and the unit and portal gates are green.
- **The portal writes about "the phone", not about "her".** The copy was written around one imagined child and the pronoun outlived the draft: a granted ask said *Her phone adds the minutes*, the collection mirror was headed *On her phone*, the policy page promised *her phone gets these limits*, the acknowledgement said *Her phone confirmed/refused*, the screen-text category described *the words on the screen she is looking at*, and one mirror line had the child consenting *herself*. A household with a son reads every one of those as a page written for somebody else, and the product is sold to any household. Each sentence now names the phone or the child without a pronoun. The Stage 1A exit gate grew a sixth rule that scans every page it renders — visible text, `aria-label` and `title` included, with `<style>`, `<script>` and HTML comments removed so the stylesheet's own prose does not count — for *she/her/hers/herself*, with a negative control proving the rule bites on a hand-made page and stays quiet on *other phones are there*. The live `/demo` and `/sign-in` pages were checked against the running portal as well as the fixtures.
- **The provisioning command scrolls in its own box at any width.** The Device Owner command is one long line in a `<pre class="command" tabindex="0">`, and it scrolled correctly at 320px only because it happened to be a block child of the page: measured in Chromium at 320px, the document is 320px wide while the box holds 646px of content in 291px and scrolls internally. The same element inside a flex or grid parent takes an automatic minimum of its min-content width — the whole command, on one line — and pushes the page sideways instead. `min-width: 0` and `max-width: 100%` make the scroll box independent of where it lands, asserted beside the existing `overflow-x`, `white-space` and focus-ring assertions in `command-box.test.mjs`.

## [0.21.0] — 2026-12-06

### Added

- **A limit says how much is left in a word, not only in a length and a number.** The limits section drew a sentence and a bar, and both were true, but a bar answers "how much" only to someone who can compare two lengths at a glance, and a tint to a palette they were never shown. Each row now carries a badge as well — **Plenty left**, **Running low**, **Used up today**, **App removed** — in the kit's own status vocabulary: a word, a silhouette and a glyph, so the state survives colour blindness, a black-and-white screenshot and a screen reader. The four states are `LimitUrgency`, decided in one place from the row's own arithmetic: *removed* before anything else, because a rule outlives the app it was set for and "used up" would be a claim about an app that is not on the phone; then *spent*; then *low* at a fifth or less of what the row started with, measured as a share rather than a fixed number of minutes so a 30-minute budget and a 90-minute one warn at the same proportion; otherwise *ok*. The threshold is inclusive, and its boundary is tested on both sides — that is the only place a threshold can be wrong without looking wrong. The badge is drawn *inside* `PdLimitProgressRow`'s merged node rather than beside it, so a row is still one TalkBack swipe that reads "Browser — 20 of 30 min left today, running low" instead of two that each say half of it. The words live in `strings.xml` with the rest of the section's copy, and each one carries the tone it is drawn in, so a badge cannot be sage while it reads as a failure.

### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **The child home is six cards, and the two that were missing were the honest ones.** The paired screen was a column of a dozen loose sections: a banner, a check-in button, a push notice, the limits, a red box for the accessibility setting, device management, consent, a receipt, a name field, a transparency paragraph with an export button, and the backup flow. It is six cards now, in the order a child asks the questions — what state this phone is in, what is left today, whether a limit can stop anything yet, what has been recorded, what this phone is called, and what is recorded with their own copy of it — each drawn by `PdCard`, or by `PdStatusBanner` where the thing *is* a status (the header and the guard), whose surface, hairline and heading are the card's. The guard stopped being a red surface drawn by hand: `PdStatusBanner` grew `announce` and `action`, so the sentence and the one button that fixes it are one container, and the failure tone turns the first appearance of *Limits cannot stop apps yet* into an interruption instead of a page read aloud — the standing header above it stays unannounced, because a live region that fires on first composition is a screen reader narrating the screen. *What this phone has recorded* became a disclosure instead of a `TextButton` that flipped a word: one kit control, a `stateDescription` so the state is spoken rather than inferred from the label, and `expand`/`collapse` attached so the actions menu can open the list — the difference between a list a switch-access user can open and one they can only stare at. The name field and the diary copy became cards with their own state (`DeviceNameCard`, `DiaryCopyCard`), which is also what keeps `PairedScreen` under detekt's complexity ceiling without a suppression, and the rename answer is now a callout in the tone the outcome deserves, announced, instead of a quiet line under the button that saved it. `MainActivity.kt` is nine functions (detekt allows eleven). Collection consent, device management and the backup/transfer flow follow the six cards rather than interrupt them: each is a surface of its own, drawn by the file that owns it, and the transfer flow is `W02-26`'s card to build. The copy is unchanged apart from the new words, the 3-argument `pairDevice`, the one-way consent gate and the paired-screen disclosure card are untouched, and no colour literal, bare `Surface` or bare `Button` was added to any screen.
- **A child's ask can be answered with half an hour, in one press.** The phone's block screen asks for a quarter of an hour (`BLOCK_REQUEST_MINUTES`), and the queue answered with exactly one button — *Approve 15 minutes* — so a parent who wanted to be generous had to leave the overview, open that phone's own page and type the number there. Each ask now offers `+15m` and `+30m` as one press each, plus **Decline**, and an ask that was made at another size keeps a button of its own (*Approve 1 hour*), because the one number a parent may want to give is the number the child asked for. The presets are absolute bonus minutes rather than steps on top of the ask, so pressing `+30m` on a fifteen-minute ask doubles it and pressing `+15m` on an hour's ask gives a quarter of it — which the backend has always allowed ("a parent may grant less than was asked"). One field carries it: `grant=15|30|asked`, read beside the two shapes that already existed (the phone page's `decision=approve` with a number, and an older bookmark posting that same pair), and `grant=asked` resolves to the request's own amount because that is the one number the route cannot know. The child's reason moved out of a paragraph in a cell and into a chip beside the app — the pills' "never break inside itself" rule had to give way there, since a 200-character note widened the ask table past a 360px phone — and the rows are sorted oldest-first in the renderer, because the overview flattens one query per phone and the order a parent reads top-down should be the order the asks arrived. Every answer keeps the WCAG 2.5.3 shape the "Approve" buttons had: the visible words are the accessible name's first words, with the app and the phone in an `sr-only` span rather than an `aria-label`, so the name cannot drift away from the label beside it.

### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **The family page's panels are one frame, one name and one time.** `pairingPanel` drew its own `<div class="panel">` and the overview wrapped it in `<details class="panel">`, so a parent with a paired phone saw two borders for one section, two headings for it — *Add another phone* beside *Set up your child's phone* — and, the sentence that made this a defect rather than untidiness, **"No phone is reporting to this family yet" printed directly above the card listing that phone**. It is a body now, and the page that knows whether this is the first phone passes that fact, so the sentence either says there is none or says each phone needs its own code. The same panel is where the code lives, and a code is three things at once: the eight characters grouped the way they are typed, the same characters spelled out for the ear (the visible code stays `aria-hidden`, so a screen reader hears "B 8 C 4 B A C 2" once instead of a word that sounds like "bate"), and a square a camera reads. Its expiry is a `<time datetime>` rather than a phrase, and asking again is a form **in the panel**: replacing a lapsed code used to mean reloading the overview and hoping the one-time cookie handed the button back, because the button was gone from the page the moment a code was on it. A failed issue keeps the form, since an error that takes the way to retry away is a dead end. `invitePanel` had the same split — a notice with no heading for the link, a `<details>` for the idle state — and both states are one panel now, named *Add the other parent*, with the expiry as a `<time>` and a refusal that comes back inside the section holding the button. `homePanel` answers about **your child** rather than *she*, and dates every fact it gives — when home was set, when the phone was last seen — through the same helper the rest of the portal uses; the secret-keeping disclosure that withdraws the only place a family ever declared is unchanged in shape and still starts closed. `requestsPage`'s command list gets `<time datetime>` on its issued column and `scope="col"` on its headers, which the ask table beside it already had. One new rule was needed for the refresh form and it had to be written in the components layer rather than borrowed from `.row`: a layer boundary beats specificity, so a utility class would have lost to `.panel form`'s grid and stretched the button the width of the panel. Verified in Chromium at 320, 360 and 1200px — the overview, the first-phone overview, Requests and the three home states report 0px horizontal overflow, every button is 44px tall, and the refresh form computes `display: flex` — with the portal e2e now proving a `grant=30` press becomes a thirty-minute bonus on the phone.

## [0.20.0] — 2026-12-06

### Added

- **The pairing field says what a code looks like before one is typed.** It said nothing at all: the label named the thing, `PairingCode.diagnose` speaks only once something is already wrong, and a parent reading eight characters off a laptop learned about the alphabet's four gaps — no `I`, no `O`, no `0`, no `1` — only after being refused. A hint now sits under an empty field and is replaced the moment the diagnosis has something more specific to say, and it lives beside the alphabet it describes rather than on the screen, so `PairingCodeTest` can hold the sentence to the parser: every glyph it calls impossible must fail `isValid` at full length, and a glyph it does not name must still pair. The `ABCD-EFGH` shape, the per-character misread sentences and the `phonediary://pair` deep link are unchanged — this adds the one case the diagnostics were silent in.

### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **The setup screen is drawn by the kit, and the promise it was burying is a block now.** All four cards — *What is recorded*, *What is kept*, *Your agreement*, *Pair this phone* — are `PdCard` rather than the v0.5 alias, so a card has one drawing, one corner radius, one fill and one place to change. The sentence that matters most on the screen was the smallest text on it: "the app cannot record audio or video, cannot read passwords, and cannot take screenshots" was the last paragraph of a bulleted list, which is where a guarantee goes to be skipped. It is `PdCalloutBox` in the kit's calm (`Ok`) tone now, held once as `PRIVACY_GUARANTEE` so the block and the test that requires it cannot drift, while the four cards stay four. *Pair this phone* hands its busy state to the button: `PdPrimaryButton(loading = …)` disables itself and draws its own spinner, so the pairing row is one target that says it is working instead of a button plus a spinner that can wrap away from the label it belongs to at 200% font scale. `MainActivity.kt` is still ten functions (detekt allows eleven), the 3-argument `pairDevice(context, toSend, consented)` is untouched and still stores the disclosure consent after enrollment, and `WarmPaperCard` is gone: the setup screen was its last caller, so the compatibility name went with it and `PrimaryAction`/`TextAction` remain for the transfer screen that still uses them.
- **The collection disclosure is a consent card, and its answers have a tone.** The v0.5.4 disclosure-acceptance gate was the last card in `ConsentAccessSection` drawn by hand — a `Surface` with its own corner radius and a `primaryContainer` fill — which made the most consequential decision in the app look like a different kind of thing from the seven categories beneath it. It is `PdConsentCard` now: 56dp, one merged spoken sentence, one forward action, and no control that takes the disclosure back, which is v0.5.6's one-way consent expressed as layout rather than as copy (`20261203173000_one_way_consent.sql` refuses a revocation outright, so a switch here could not be honoured). Its state line is honest about what it is — *Not accepted yet. Nothing is collected until you accept.* — and the card still appears only before acceptance. The answer to an enable was a paragraph in the error colour, which meant a refusal and a success read identically: "Disclosure accepted on this phone. Category consent will sync when the connection is available." was reassurance printed in red, and it was never announced. Both are `PdCalloutBox` now, carrying the tone the code that produced them knows to be true — calm (`Ok`) for an accepted disclosure whose follow-up sync has not landed, failure (`Bad`) for a refusal — and announced through the tone's live region, so a sentence that appears while the eye is still on the button is also heard. `ConsentAccessSectionTest`, `OnboardingAccessibilityTest`, `ComposeSemanticsContractTest` and `PhoneDiaryComponentsTest` hold all of it: four `PdCard`s and no alias, the guarantee drawn in `Ok`, the pairing button's `loading` state and no second spinner, the hint, the gate as a consent card with no toggle and no hand-rolled surface, the notice announced in its own tone, and no bare `Button`, `TextButton` or `Surface` anywhere in either file.
- **A block screen says which of four things happened, and three of them are not "time's up".** Every block used to open with *Time's up for YouTube*: true when a daily budget ran out, and false in the other three cases the phone actually enforces. A parent who paused the phone had not spent a budget; an app set to always blocked never had one; bedtime is a household routine rather than a limit. The screen now names its cause — **Daily limit**, **Bedtime**, **Paused by parent**, **Not available** — as a glyph and a word above a cause-specific headline, body and footer, and the guard classifies the block when it launches it (`BlockCause`) instead of leaving the screen to guess from the numbers. With it, two smaller honesties arrive. A pause names the hour it ends instead of "for now", because `PauseStore.activeDeadline()` returns only a deadline that is still in force — the old read returned an expired instant, so a screen launched in the second a pause lapsed could name an hour already gone. And a rule of zero seconds reads as *not available*, with no ask button at all: fifteen more minutes on an always-blocked app is a promise the rules do not measure. The ask is offered only under a daily limit, which is also the only cause where asking changes anything — a bedtime would become a late-night negotiation, and a pause would contradict a decision a parent just made by hand. The summary card draws a budget bar only when there is a budget (a 0/0 bar measures nothing), the schedule pill only when there is a window, and the *Emergency calls always work* line under all of them.
- **Bedtime is enforced on the phone, not only drawn in the portal.** A family policy's bedtime window was applied by the Device Owner reconcile path and nowhere else, so an overlay-mode phone stored the window, showed it in the portal, and let the child keep using apps through it. `AppGuardService.enforce()` now checks the window for managed apps before the budget, blocks with the *Bedtime* cause and the hour the window ends, and the block screen releases when the window closes — the same `ScheduleEvaluator` arithmetic the Device Owner boundary already used, so the two paths cannot disagree about when the night is over. `PolicyStore.bedtimeWindow()` is the one parser for the signed policy's window.
- **Asking a parent has six states, including the one that used to be silence: no.** The ask's progress was a nullable string, so *asking*, *a parent has it* and *it did not leave* were the same value, and the button stayed dead after a failure. It is now `AskStatus`: **Idle**, **Sending**, **Sent**, **Approved**, **Denied** and **OfflineError** — each with the prefix the screen prints ("Sending", "Sent", "Approved", "Not approved", "Offline"/"Not sent"), the sentence it carries, and the politeness of its live region. A failure is the one state announced assertively, because the button the child pressed did not do what it looked like it did; progress and answers wait their turn. **Denied was previously unreachable**: a parent's no issues no command, so the phone had no way to learn it and the child watched "Sent" forever. The screen now reads the request row the device is allowed to see (`time_requests_read` admits `device_id = current_device_id()`) on its existing once-a-minute sync beat, and a `denied` or lapsed request becomes *A parent couldn't add more time right now* with only Close left — the calm ending the plan asked for, not a status that lies by standing still. An approval needs no new branch: the grant is what releases the app, and the screen shows *A parent added more time. Returning to YouTube…* for one 1.2s beat before it closes, so the child sees why the screen went away instead of being dropped into the app mid-tap.
- **The block screen's ask is four parameters, and its words are one value.** `BlockScreen` took nine arguments in the version the plan reviewed and two after the last pass; it is now exactly four — `BlockScreenState`, plus choose-a-reason, ask, and close — with the guard's facts and the ask's progress bundled into `BlockScreenState` and `BlockRequestUiState`. The chip the child tapped lives in that bundle, so a second block on the same (reused) activity replaces the numbers, the cause, the app's name, the chip and the answer in one assignment (`BlockScreenState.forBlock`), and an in-flight ask is cancelled with the block it belonged to (a request generation plus a package check drops an answer that arrives after the child has moved on). The reason chips joined the shared component kit's 48dp `PdReasonChipGroup`, which now grows a check mark on the chosen chip and carries a *Selected*/*Not selected* state description, so the choice survives a greyscale screenshot and a screen reader rather than relying on a fill.

## [0.19.0] — 2026-12-06

### Added

- **A tablet draws a page now, instead of a phone screen stretched across it.** Every screen in this app was written as though it owned a 360dp phone, which it did: `fillMaxWidth()` meant the window, and on a tablet, a foldable opened flat, or a phone in a desktop window, that window is wide enough to draw a line of 14sp body text nobody can follow back to the left edge. The app's window is now a page frame: content is measured into a column that stops at **600dp** and sits centred in whatever space is left, so a phone is unchanged (it is narrower than the cap, so the column is the window), while a 1,100dp tablet gets a 600dp page with the paper running past it on both sides. It is one place — `ui/ResponsiveLayout.kt`, drawn through `AppSurface`, which every Compose tree already had to be inside — so a screen added later inherits the behaviour by existing rather than by remembering. The same file settles the other half of an edge-to-edge window: the page is padded away from the status bar, the navigation bar, the display cutout, a floating window's caption bar and the keyboard, as **one union**. That last detail is the card's sharpest edge: the plan names `navigationBarsPadding()` and `imePadding()`, and applying both in sequence is what must not happen — while the keyboard is open its inset already reaches the bottom of the window, navigation bar included, so padding for the bar and then for the keys leaves a gesture-bar-high strip of nothing above the keyboard. `MainActivity` also asks for `android:windowSoftInputMode="adjustResize"` (verified in the merged manifest inside the built APK, `0x10`, not in the source file alone): every text field in the app is on that screen, and without it the platform pans the window while the frame's own keyboard inset moves the content — two corrections for one keyboard. The block screen is drawn through the same window now, so a wall of text is also clear of the status bar and centred on a tablet instead of running edge to edge.
- **A pair of buttons wraps at 200% font scale instead of losing its second label.** Android offers 200% text as *Largest* in accessibility settings, and the parent who chose it is the one who cannot read a button whose label is cut off at the screen's edge. `PdActionFlow` is a `FlowRow` on the shared scale — 12dp between actions on a line, 8dp between lines — and it now draws the pairing row (the button and its spinner) and the export/import pair, which were the two `Row`s in the app that held full-width actions. `ResponsiveLayoutTest` is the contract, in the two forms this module can check without a Compose test runtime: arithmetic (`pdPageWidth` never exceeds the cap, never narrows as the window widens, and 600dp itself is not a special case) and structure (`PdResponsiveFrame` measures the window and centres the column, the insets are one union with no `.imePadding()` or `.navigationBarsPadding()` stacked anywhere, window insets have exactly one home, every `setContent` tree is inside `AppSurface`, `adjustResize` is pinned beside the deep link's `singleTop`, and no primary action may sit in a `Row`). The plan's other item — replacing a hardcoded `Color(0xFFFFF4E5)` in a `GuardSection` — has nothing left to replace in this tree: there is no such composable and no colour literal outside the palette, which `ComposeSemanticsContractTest` already sweeps every file for.
- **A daily limit is five words now, and the page says which one it is.** The limits page asked for a number per app in a box that came filled with `60`, which meant a parent had to know that `0` closes the app for the day, that `1440` is a full day, and that anything between is counted to the minute. Each app row is a row of chips — **15m**, **30m**, **1h**, **Unlimited**, **Blocked** — and a sixth, **Exact**, keeps the number box for the parent who wants forty-five minutes. The chosen chip is drawn by `:has(:checked)`, so the state is a real radio in a real form and the colour is the stylesheet's answer to it: no script, arrow keys still move between the presets, and the chip is a 44px target whose focus ring is drawn on the label because the input inside it is invisible. The six values are held in one table (`APP_BUDGET_PRESETS` in `portal/src/lib/policy-editor.js`) that the page renders, the publish route reads and the tests post, so the page cannot offer a preset the backend does not understand. *Unlimited* means **no rule at all**, not a 1,440-minute budget: a day-long limit is a limit the phone enforces and the page counts, and a parent who says "no limit" should get the absence of one. The route reads three shapes that all still publish — the preset word, the `exact` box beside it, and the plain number an older bookmarked form or a harness sends — and anything else is a form error naming the app rather than a quiet default. Verified end to end on the local stack: choosing **1h** stored `daily_budget_seconds: 3600`, choosing **Unlimited** stored no rule and the "1 app limit" line disappeared.
- **The seven collection switches now show what the phone will say it collects.** Asking "does this policy require notification text" is an engineer's question; "what will my daughter's phone show her it is collecting" is a parent's, and the page answered the first one only. Beside the seven switches is a card in the phone's own words — *which apps ran and for how long*, *roughly where the phone is*, *the words on the screen she is looking at* — and each line is drawn by the switch that shares its token (`collection_1`…`collection_7`) through a `:has()` rule, so the preview is the form's own state and not a second copy that could drift. Nothing switched on shows one sentence saying so rather than an empty box. The switches themselves are custom: a checkbox drawn as a 44px track and knob that takes the accent when it is on, with the state carried by shape and colour together and re-drawn in the system's highlight pair under Windows High Contrast.
- **A bedtime is a night across a day.** Two clock times that look backwards — 21:00 to 07:00 — were the one setting on the advanced page a parent had to work out in her head. A 24-cell bar now paints the hours inside the window, so the shape of the night is visible at a glance while the sentence beside it keeps the exact minutes ("Bedtime runs from 21:00 to 07:00, crossing midnight — 10 hours"). The cells are coloured by the server, which already knows both times, so there is nothing to compute in CSS and nothing to script; the figure is hidden from assistive technology because it repeats the sentence rather than adding to it.

### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **Publish follows the parent down the page.** The limits page is as long as the phone's app list, and *Publish these limits* sat below every row of it. The publish row is `position: sticky` at the bottom of the form — inside the form, so it still submits, and opaque, so it does not sit over the numbers it is saving. The page's existing scroll padding already reserves the room it occupies.
- **A table on a phone is a list of cards.** Six columns at 360px was either a sideways drag that loses the other cells while you look at one, or six words a line under a heading already scrolled past. A table marked `.table-cards` restates its own headers beside each cell from the cell's `data-label`, so a row reads top to bottom as a card; the transform lives in `@media screen and (max-width: 40rem)`, so a printed page keeps its table and its repeating header. The opt-in is deliberate — a two-column table of name and count is already a list — and the limits, asks, commands, usage, sessions and reports tables all carry their labels. A cell with no label spans the card instead of showing an empty label column.
- **The pause control is a row of chips.** Four words in a native picker was a second screen on a phone for a decision made in one motion. *15m*, *30m*, *1h*, *24h* are radios now, the visible word is short and the accessible name still says the whole duration ("1h — 1 hour"), and the form still posts one `pause_minutes` value, so the route did not change.

### Fixed

- **Two things could push the page sideways at 360px, and both are gone.** A fieldset's own default minimum is its content's min-content width, and a grid track's automatic minimum is its widest child's — so the advanced page's hardening-profile `<select>`, sized by its longest option ("Hybrid native suspension with visible fallback", 393px), widened its fieldset, its column and then the document by 51px. Fieldsets and form controls now declare `min-width: 0` and `max-width: 100%`, and every `.stack` column has an explicit zero floor (`minmax(0, 1fr)`). Separately, a status badge was `white-space: nowrap`, and "Waiting for this phone to check in" pushed the device page 80px wide; a badge label wraps now, which changes nothing for a two-word label that fits. All nine pages a parent can reach were measured in a real browser at 360px — 0px of horizontal overflow on every one, and no form control under the 44px floor. `portal/test/forms-ui-kit.test.mjs` holds the shrink rules, the chips, the switches, the mirror, the bar, the sticky row and the card transform; `policy-editor.test.mjs` holds the budget's three posted shapes.

## [0.18.0] — 2026-12-06

### Added

- **Seven components, drawn once, so a screen chooses what a thing is instead of re-deciding how it looks.** Every screen in this app had been assembling its own card, its own tinted notice, its own consent row, its own button, its own budget bar, its own row of reason chips and its own status line, and each drawing was slightly different: a card at a 12dp corner beside one at 16, a button on the 48dp floor beside one at Material's 40, a failure in the error colour because red is easy to reach for. `PhoneDiaryComponents.kt` is now the one drawing of each — `PdCard`, `PdCalloutBox`, `PdConsentCard`, `PdPrimaryButton`/`PdSecondaryButton`/`PdDangerButton`, `PdLimitProgressRow`, `PdReasonChipGroup` and `PdStatusBanner` — and the numbers the plan names are enforced rather than described: a consent card is 56dp, a limit bar is 8dp, every control a finger presses applies the same 48dp floor through `minimumTouchTarget()`, and a busy button shows an inline spinner in its own content colour instead of swapping in a second sentence. The kit contains **no colour literal** — every fill, ink and boundary is a Material role or an extended role, and a callout or a banner resolves its tone through the same `pdBadgeColors()` the status badges use, so the 5 modes × 5 tones contrast measurement that guards a badge now guards the notice boxes too. It contains no *chosen* measurement either: sizes come from `PdComponentMetrics`, spacing from `PhoneDiarySpacing`, corners from `PhoneDiaryRadii`, and the only literal is the `0.dp` gap in a budget bar, which is the absence of a size rather than a size. The file lands at ten functions — detekt allows eleven per file, private helpers included — so a screen's own helpers stay with the screen instead of drifting into the kit.

- **The screens that had their own copy use it now, and the pieces they replaced are gone.** The limits section no longer draws its own row (`PdLimitProgressRow` takes the sentence, the fraction and the `ProgressBarRangeInfo` the screen computed, so the announced number still cannot drift from the bar); the collection rows are `PdConsentCard`, which keeps the one forward-only action, the one spoken sentence and the 56dp floor, and draws its tick on a `Canvas` whose duration is the platform's *animator duration scale* times the kit's 180ms — so a person who turned animations off gets the tick on the first frame rather than a control that moves anyway; the block screen's five reason chips are `PdReasonChipGroup` (wrapping `FlowRow`, 48dp targets, the words still from `strings.xml`, a second tap still clearing the choice) and its two buttons are the kit's; the paired screen's state is one `PdStatusBanner` carrying the tone, the silhouette, the glyph and the sentence `SyncProblem` already classifies; the transfer screen's *Export and clear* is `PdDangerButton` in the failure container rather than a quiet text link; the push note is a callout and its button is the outlined secondary weight; and *Check in now* uses the kit's `loading` state. `WarmPaperCard` and `PrimaryAction` remain as the v0.5 names for `PdCard` and `PdPrimaryButton`, so the screens written before the kit did not have to change to get the new drawing.

- **The source-reading guard that was quietly deleting code has been fixed.** `SourceFixture.codeOnly` strips comments before a contract test reads a composable's body, and it did that with two regular expressions. The import picker's wildcard MIME type on the transfer screen contains a comment opener, so the block-comment pattern opened a comment *inside a string literal* and closed it at the next real terminator — deleting sixty-odd lines of `MainActivity.kt` from every guard that read that file, silently, and in the direction of passing. It now walks the source once, keeps string and character literals verbatim, and replaces each comment with the newlines it contained so the line numbers still match an editor. `PhoneDiaryComponentsTest` is the kit's own contract: the nine components exist, the floor is on every control, the consent card is 56dp and one spoken sentence, the tick's duration follows the platform's scale (0 → 0, 0.5 → half, 2 → double), the limit row is one node, the chips wrap, no colour or chosen measurement is spelled, the file stays inside detekt's budget, and each screen draws its rows, chips, buttons and banners through the kit rather than a second copy.
### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **The portal's stylesheet has an order now, and a phone gets a menu.** The sheet was one list of rules whose order was the only thing deciding what won: a rule written at the bottom beat one written at the top whatever their selectors said, and the only defence was a comment asking the next person to place it carefully. It now declares eight layers once — `reset`, `tokens`, `themes`, `base`, `layout`, `components`, `utilities`, `overrides` — and every rule sits in one of them, so a layer boundary beats specificity and the layer a rule belongs to is the decision rather than where it happened to be typed. Three policies travel with it. The page clips horizontal overflow at the root and sets scroll padding top and bottom, so a link into the page lands clear of both edges (WCAG 2.2 AA 2.4.11) without turning the document into a scroll container. The focus indicator is two rings — the surface inside, the accent outside — so it stays visible on a control that is already filled with the accent, and High Contrast gets it back as a system `Highlight` outline. And on a phone the four family links are a `<details>` menu instead of a scrolling row: the summary is a 44px target carrying the waiting count, opening it drops a panel out of the bar rather than pushing the page down, every link is a 44px row, and the same list is rendered twice — once for the bar above 900px, once for the drawer below it — so the two cannot disagree about where they go, with only one of them ever displayed. An account page has one link and gets no menu. `portal/test/css-architecture.test.mjs` parses the sheet rather than grepping it: the eight names in order, no rule outside a layer (with a negative control, so an empty offender list cannot mean a broken scanner), no `!important` outside the reduced-motion block, the scroll paddings, the two rings, and no `url()` or `@import` in any rule.
- **A card is measured by its own width, and OLED's elevation is a hairline.** The family page's cards are a third of a dashboard on a laptop and the whole page on a phone, which is a question a viewport query cannot answer: a card and a panel are now query containers, so the card's title and its *named by the phone* badge share a line while the card has room for both and stack when it has not, a note that opens takes the card's full width instead of the width of its own pill, and a panel's button hugs its label on a desktop panel while keeping the whole width on a phone. The family page counts its columns in twelfths above 1200px (`.dashboard-grid`), so a card can be a third, a half or a whole row without a breakpoint per arrangement. True black has no room for a drop shadow, so `--card-edge` is each theme's own border colour and OLED's is lifted from `#1a1a1a` to `#262626`: the edge is the elevation, and it is the same edge the chrome already draws. The stylesheet still owns exactly one `box-shadow` — the inner ring of the focus halo. The work was checked against the stylesheet it replaces by comparing the computed style of every element on five pages, in three themes, at up to four widths; that is how the one real cascade regression (a vertical form losing its slightly looser gap to a utility across a layer boundary) was found and fixed.

## [0.17.0] — 2026-12-06

### Added

- **A state is said three ways at once now, so colour is never the only thing carrying it.** The portal and the phone both marked statuses with a tinted pill — sage for *managed*, amber for *not on the phone yet*, brick for *rejected* — which is legible to a reader who can tell those three hues apart and to nobody else. Every status that has a consequence is a badge now: a **shape** (circle, triangle, square, diamond or bar), a **glyph** (tick, warning triangle, cross, shield or hourglass) and the **word**, in that order. No two tones share a silhouette, so the badge still reads in a greyscale screenshot, in a printed report, and under Windows High Contrast, which is what WCAG 1.4.1 actually asks for; the shapes are inline `<path>` data rather than a background image so they survive all three. The label is measured rather than eyeballed: 5 themes × 5 tones on the portal, held to a 7.74:1 floor (`portal/test/badges-empty-states.test.mjs`), and 5 modes × 5 tones on Android against the palette the app draws (`PhoneDiaryBadgesTest`). Neither surface uses a solid fill for the label, because the solid success pair measured 6.37:1 in the light theme — one mode passing is not a system passing. On the phone the label takes the mode's reading ink and the tone lives in the container, the glyph and the boundary: the portal's soft containers carry their own ink at 9.45:1, but Android's dark amber measured 7.49:1 and its dark sage 7.05:1, so a tone-coloured label would have made the AAA claim false on one surface only. The badges are wired where a state was already being read — a phone's policy state on the family page and its own page, whether limits can hold, whether the last revision is in force, the current browser session, how an account signs in, a command's result, the management state on the device-owner screen — and the count pill beside *Requests* stays a plain pill, because a count is a number rather than a status.
- **Sixteen icons and five drawings, drawn once and used twice.** The app had no icon set at all (three notification glyphs, drawn for the status bar) and the portal had none either, so "a phone", "a limit", "paused" and "waiting" were words on both surfaces. `portal/src/lib/icons.js` is now the one drawing of sixteen 24×24 icons — phone, clock, moon, pause, lock, shield, check, alert, cross, search, refresh, backup, restore, key, pin, hourglass — as pure paths on a 24 grid, stroked at 1.75 with round caps and joins, in `currentColor` so one drawing serves five themes and needs no second version for dark. `tools/gen-icon-assets.mjs` writes the sixteen `ic_pd_*.xml` VectorDrawables from that table and `portal/test/iconography.test.mjs` compares every generated file to the drawing it came from, parses each path's command stream (including arc flags) rather than trusting it to look right, and proves the icon is a tintable mask — one placeholder ink, no design colour, no theme attribute, no font, no external reference. Five spot illustrations for the places where a page has nothing to show — a quiet hill, an answered envelope, a phone waiting to be paired, a page under a magnifier, an hourglass — are drawn in five roles (parchment, deep parchment, sage, soft sage, rule) that resolve to each theme's own tokens, so a new theme needs no new artwork. On Android the artwork names `@color/pd_ill_*` resources in `values/` and `values-night/`, and `IconographyAssetsTest` compares those five values to `PhoneDiaryPalette`'s own roles so a retuned mode cannot leave its drawings behind. The one artwork colour that is not a semantic role — `parchmentDeep` — is declared in `PhoneDiaryModeColors`, so a mode that forgot it would not compile, and both surfaces carry the same value.
- **An empty page looks like a quiet room instead of a page that failed.** *Nothing waiting*, *No phones are connected yet*, *No matches*, *No app activity recorded yet* and *No diary entries yet* each keep the sentence they already had — the wording a dozen tests and three UX reviews pinned — and gain one of the five drawings beside it inside a dashed-rule block, which says "nothing here yet" without the red that says "something is wrong". A page past the end of a result set deliberately gets no drawing: it did not match nothing, it ran off the end of something that exists. The phone's own empty state, *No app has a daily limit today*, gets the quiet hill too.

## [0.16.0] — 2026-12-06

### Added

- **Five visual modes, and a light and a dark that are the same two on the phone and on the portal.** The app could draw a warm-paper light scheme and a warm-charcoal night; the portal could draw light, dark and a true-black OLED. That is not a design system, it is four half-systems: a colour corrected in one place could be missed in three others, and the phone and the portal disagreed about what "dark" was. Both surfaces now name the same five modes — `Light`, `Dark`, `OLED`, `HC-Light`, `HC-Dark` — with the same identifiers (`light`, `dark`, `oled`, `hc-light`, `hc-dark`), so the portal's `pd_theme` cookie and the app's theme enum spell a mode the same way. On Android the modes are five Material 3 `ColorScheme` values built from one palette, and the roles are declared once in `PhoneDiaryModeColors`, which each mode implements: a mode that forgot `onTertiaryContainer` no longer compiles instead of silently inheriting a Material baseline green. The two high-contrast modes are the extremes rather than a tint — black on white, white on black — with the action colours pushed to their deep ends or lifted to pastels, and their outline is `#3A3A3A`/`#D0D0D0` so a border or a focus ring is visible at a glance. Both are selectable from the portal header (*Contrast light*, *Contrast dark*) and are accepted by `THEMES`, because a theme nobody can reach is a theme that does not exist. The app follows the system's light/dark answer until an appearance preference names one of the other three. Light is now `#FBFAF8` and dark `#16171A` — the portal's own page colours — with the warm `#F7F4EE` kept as the raised surface so the paper identity survives the unification; the launch window in `values/colors.xml` and `values-night/colors.xml` moved with it, and `WindowThemeTest` still holds the two together.
- **170 measured contrast pairs per surface, and the defect that made the card.** A filled accent button carried a literal white in the dark and OLED themes: 2:1 against the pale sage, which is legible to nobody. The ink on a pale accent is `#0b1f19` now — in Dark, OLED and HC-Dark — declared as `--on-accent` and aliased as `--accent-fg`, so the two names cannot disagree and a stylesheet from an earlier release still resolves. Every pair a screen can draw is measured rather than assumed: 34 pairs in each of the five modes, 170 measurements on Android (`PhoneDiaryThemeTest`) and 170 on the portal (`portal/test/theme-tokens.test.mjs`), each held to its WCAG 2.2 floor — 4.5:1 for ordinary text, 7:1 for the AAA pairs that carry the reading, 3:1 for a boundary that means something. The portal's token blocks are generated from one table instead of written out five times, so a value that appears once cannot be corrected in four places and missed in the fifth, and a test asserts the stylesheet's declarations still equal that table. The amber has one value per theme — `#8A5A1A` light, `#D8A75C` dark — and `--warn` is an alias of it rather than a second amber.

### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **One type scale, one spacing scale, one radius scale, and digits that do not jump.** Sizes used to be chosen at the call site — 13.9px here, 14.7px there — which reads as unsettled even when no single size is wrong. The app's text now comes from a modular scale of nine steps, each 1.2× the last (10, 12, 14, 17, 21, 25, 30, 36, 43sp), mapped onto Material's fifteen slots; the portal's comes from a seven-step major second (0.79 → 1.602rem). Every style carries tabular figures (`fontFeatureSettings = "tnum"` in Compose, `font-variant-numeric: tabular-nums` on the portal), because every screen here is full of counts, durations and revisions, and proportional digits make a countdown move the sentence under the reader as it ticks. Gaps and corners come from a 4dp/4px grid (`PhoneDiarySpacing`, `PhoneDiaryRadii`, `--space-*`, `--radius-*`), with a hairline and a pill as the two deliberate exceptions. `PhoneDiaryThemeTest` holds the Android scale to its ratio and its line heights, and asserts every step is on the grid; the portal's test does the same for the CSS.
- **The notice variants are tinted blocks now, and the tokens they use are measured.** A warning, a failure and a confirmation were the same card with a different 3px left border, which relied on one edge to say which of three things had happened. They carry their container now — `--tertiary-soft`, `--bad-soft`, `--ok-soft` — and the ink on each is one of the contrast pairs above, so the block is readable rather than merely coloured. `--ok` replaced a `#3f9a5a` fallback that measured 3.5:1 on white: the one colour in the stylesheet that never cleared AA on its own.


## [0.15.0] — 2026-12-06

### Added

- **The accessibility and CSP rules are a gate now, not something a reviewer remembers.** Every page this product shows a parent is rendered offline from `portal/src/views.js` — with fixtures that reach its populated branches: a pairing square, a rejected revision, a child's waiting ask, a home with a fix, an empty family, a refused bedtime, a search that matched nothing — and audited against five rules: no inline `style=` and no `on…=` handler (the CSP is `default-src 'self'`, so either would be silently dropped); exactly one `<main>` and one `<h1>` per page; a name on every `<input>`, `<select>` and `<textarea>` (an explicit `<label for>`, a wrapping `<label>`, `aria-label` or `aria-labelledby`); a `csrf` input in every `<form method="post">`; and every inline `<svg>` either decorative (`aria-hidden="true"`) or a named image (`role="img"` and a `<title>`). `portal/test/a11y-csp-audit.test.mjs` is deliberately offline — the renderers are pure functions, so it needs no database, no Supabase and no network and runs in the same `node --test test/*.test.mjs` sweep as the rest of the portal units. It also refuses to go quiet: a test fails if a `*Page` export exists that the audit does not render, another fails if the fixtures stop producing the forms, controls, tables and drawings the rules are meant to walk, and each rule has a negative control — a hand-made page that breaks exactly that rule, asserted to be caught — so an empty failure list cannot mean a broken regex. The audit found one real gap on its first run: the pairing square had `role="img"` and `aria-label` but no `<title>`, so the SVG now carries the same sentence as a `<title>` as well (the ARIA attribute still wins where both are supported, so it is announced once). The Android half, `ComposeSemanticsContractTest`, holds the semantic vocabulary the Wave-02 screens share: `MinimumTouchTarget` is 48dp and is declared once, `minimumTouchTarget()` is the only way the kit applies it, `heading()` has one owner (`SectionHeading`) and cards render their titles through it, `SummaryBlock` merges its children and carries `summarySpeech`, `BackupNoticeLine` takes its live-region mode from the notice's tone and clears its spinner, the block screen announces its answer politely and puts its own chips and buttons on the floor, the limit row is one node whose announced range is `LimitsSummary.progress` — called directly, so the announcement cannot drift from the bar — and no file outside the theme module may spell `Color(0x…`. Both suites are wired into `tools/check-ci.sh` as a named *Stage 1A exit gate* that runs first and fails fast, and into `.github/workflows/ci.yml` as blocking steps (the portal audit by name; the Android suite through a step that fails if the class did not run at all, not only if it failed). The JDK/SDK preflight the Android half used moved into `tools/android-env.sh`, sourced by both scripts, so the targeted run and the full gate cannot disagree about which Java compiles the app.

## [0.14.0] — 2026-12-06

### Fixed

- **Forgetting home takes a confirmation now.** *Forget where home is* was a button sitting under the sentence saying home was set, so a thumb scrolling the family page could delete the one place the family ever declared and read the consequence afterwards. It is a `<details class="confirm">` disclosure now — closed until asked, the same shape as the Danger Zone's confirmations, and native HTML, so it opens with scripts off and needs no handler to do it. The sentence inside says what goes and what stays, because *forget* sounds larger than it is: the places already in the diary are untouched, and home can be set again from the last place the phone reports. The rule that separates it from the sentence above it reads the theme's line token on screen, `CanvasText` in Windows High Contrast and black on paper, so the confirmation is visibly a separate thing in all three. `portal/test/home.test.mjs` pins the disclosure starting closed, the one form that reaches `/f/<family>/home/clear`, the CSRF token it carries, and the explanation arriving before the button; `portal/test/confirm-disclosure.test.mjs` pins the stylesheet rules and their two fallbacks.
- **The command that makes a phone managed is a box you can read and copy.** The Device Owner walkthrough printed `adb shell dpm set-device-owner com.jeffers.phonediary/.admin.PhoneDiaryAdmin` as a `<code>` inside a paragraph on one page and as a bare `<pre>` on the other. The first wrapped wherever the line reached, and a shell command broken across lines is a command that runs wrong; the second scrolls with no focus ring, so a keyboard could not reach the overflow at all — WCAG 2.1.1 asks that a region which scrolls be focusable. Both pages now render it as `<pre class="command" tabindex="0"><code>…</code></pre>`: it scrolls sideways instead of wrapping, keeps the monospace face a command is read in, and takes focus with a ring that is the accent on screen and `Highlight` under Windows High Contrast. Its surface is the page colour rather than the card colour, so it reads as something inset into the panel, and it prints as black on white. `portal/test/owner-page.test.mjs` and `portal/test/managed-phone.test.mjs` pin the element on both pages; `portal/test/command-box.test.mjs` pins the scroll, both focus rings, and the paper and forced-colour fallbacks.
### Added

- **The header says when a child is waiting, on every page.** An unanswered ask was counted on Requests and, since the overview learned to lead with it, on the overview — so a parent reading the diary or staring at a phone's limits could not tell that a child was waiting on her without going back to look. The family navigation now carries a small count pill beside *Requests*, drawn from one family-wide `pendingAsksCount()` (`head: true`, filtered by `family_id` and `state = 'pending'`) that the shared `/f/*` guard asks once per request and hands to `familyLayout()`. That is why the number is in the frame rather than in each page: twenty-odd routes pass through the helper, none of them can forget it, and none of them can disagree with the page beside it. The visible digits are `aria-hidden` and followed by an sr-only sentence, so the link is announced once — "Requests (2 pending)" — instead of "Requests 2 (2 pending)", and the visible word still begins the spoken name, which is what WCAG 2.5.3 asks of speech input. Zero renders nothing at all: a pill reading 0 would sit in the header of every quiet day, and a value that is not a whole count (a fraction, a negative, a string with markup in it) renders nothing rather than a plausible-looking figure. `header.bar nav a` is `white-space: nowrap`, so the count cannot wrap away from the link it belongs to; the nav scrolls sideways at narrow widths until the mobile drawer lands. The other half of the card was already half-built: the three family links carried `aria-current="page"`, and the single *Account* link now says it too on the account, passkeys and sessions pages, so the one header link a signed-in parent uses most is no longer silent about the page she is on. `portal/test/header-asks-badge.test.mjs` pins the pill and its spoken name, zero and non-numeric counts, the current-page marking, the account state, the stylesheet rule, the family-wide query (with a recording client), and — by reading `index.js`, which starts a server at import time — that every family route goes through `familyLayout()` and that the guard counts before the page renders. The portal e2e counts the badge from the database, checks it on the overview *and* on a phone's page, and checks that answering the last ask removes it.
### Fixed

- **A release build now refuses a versionCode that is not newer than the last published one.** The daily counter is a file, but its default path used to follow `XDG_STATE_HOME`, so an interactive shell and a service could keep two counters for the same day. A build that took the lower one produced a code the phone rejects as a downgrade (`INSTALL_FAILED_VERSION_DOWNGRADE`) and F-Droid offers no update for. `versioning.gradle.kts` now always uses `~/.config/phone-diary/build-counter.properties`, and `tools/build-release.sh` refuses to publish when the built code is at or below the highest published code, read from the APKs in the F-Droid repository. `tools/test-version-order.sh` covers the refusal and `tools/test-version-code.sh` covers the single path.

## [0.13.0] — 2026-12-06

### Added

- **A pairing code is also a square a camera can read.** Setting up a child's phone used to mean reading eight characters off the portal and typing them into an app on a phone held in the other hand — a transcription with four chances to go wrong that the alphabet already spends four letters avoiding. The family page, and *Add another phone* under it, now show the same code as a QR beside the letters, so the child's phone camera can open Phone Diary with the code already in the field. The letters stay: a phone with a cracked lens, a parent on the end of a phone call, and a screen reader all still get them, and the square is what makes the common case one press instead of eight. `portal/src/lib/qr-svg.js` is the encoder — ISO/IEC 18004 versions 1-4 at error-correction level M, chosen because the link `phonediary://pair?code=ABCDEFGH` is 31 bytes, which is one byte past version 2 and well inside version 3's 42. It is written here rather than imported or outsourced for the two reasons this portal has exactly three dependencies: a QR image service would post the one secret on the page to a third party, and it would need `img-src https:` in a CSP that deliberately has no exception at all. The symbol is emitted as one `<path>` — every dark module a subpath, runs merged left to right — over one white `<rect>` that *is* the quiet zone: the four light modules around a QR are part of the code, and drawing them in the stylesheet would have let the dark and OLED themes paint them black. `shape-rendering="crispEdges"` keeps a renderer from averaging the two colours across every module boundary, which is the blur a camera's own binariser then has to undo, and `forced-color-adjust: none` keeps Windows High Contrast from painting the quiet zone and the modules the same colour and leaving a black rectangle; both are pinned in `pairing-qr.test.mjs`. The screen part is `role="img"` with a sentence, plus a visible code hidden from the assistive tree in favour of a spelled-out *"Pairing code: A B C D E F G H"*, because a screen reader that reads `ABCD-EFGH` as a word hands over a code nobody can type. A code that is not eight characters of the alphabet produces no square at all rather than one that scans into *"that code is not valid"* — the parent cannot tell which half of the screen lied. The tests compare four symbols (versions 1-4, byte and alphanumeric) against `portal/test/qr-reference.json`, produced by `python-qrcode`, which shares no code with this module: the test asks for the reference's version and mask explicitly, so what is compared is geometry — encoding, Reed-Solomon, interleaving, placement, format bits — rather than which mask won a penalty contest. This encoder scores the whole symbol with the format bits drawn, as §8.8.2 describes, so its own automatic mask can land differently from a library that scores before drawing them; both symbols decode. A reader restated from the standard's figures then reads the payload back out of the matrix for every version, each SVG's `d` is parsed back into the grid it claims to draw, and — by hand, because there is no decoder in the suite — OpenCV read `phonediary://pair?code=ABCDEFGH` out of a screenshot of the rendered page at 160 px wide.
- **The phone's week is drawn, not only counted.** The stats page answered *"how was the week?"* with four tables of figures and a forty-pixel bar, so a parent had to add the week up in her head and a screen reader read one cell at a time. Three server-rendered SVG charts now sit above the numbers those tables already carry: screen time per day, app opens and notifications per day as one stacked column each, and foreground time per app as horizontal bars. They are drawn by a new `portal/src/lib/charts.js` from the same rows the tables are built from — the screen-time series is `usage_buckets` summed per local date for the window, walked with `reportDates()` in the phone's own timezone, and the other two come from `rpc_device_stats_v1`. Nothing runs in the browser: no chart library, no inline `style=""`, no request off-site, so the CSP is still `default-src 'self'`. That constraint has one shape worth knowing about, because it looks like a bug in the code: an SVG presentation attribute cannot read a custom property (`fill="var(--accent)"` is parsed with SVG's own grammar and dropped), so the module writes only classes and the stylesheet gives them the theme's tokens. Each chart is one `role="img"` named by a `<title>` and described by a `<desc>` that states the figures in words, and each is paired with a semantic table — a `<caption>`, `<th scope="col">` and `<th scope="row">` — so the numbers exist as text as well as as paint. WCAG 1.4.1 is why the two-series chart draws one series solid and the other in diagonal hatching under a legend that names both, rather than asking a reader to tell two greens apart. And a day the phone did not report is a dashed mark on the baseline and *No report* in the table, never a short bar: "nothing was recorded" and "nothing was used" are opposite facts, and a chart that draws both the same way turns a phone that was off into a child who hardly touched it. The screen-time chart draws at most thirty-one bars — more than a phone can show legibly — and says so, while its table lists every day it was given. `portal/test/charts-svg.test.mjs` pins the escaping of device-supplied text, the accessible name, zero inline styles and zero remote references, the empty-window sentences, the no-report distinction, bar proportionality, the thirty-one-bar cap, the hatch pattern, and that every axis label fits inside the drawing.

### Fixed

- **The bar beside a day's count is a bar again.** `.meter` was drawn at `opacity: .35`, about 1.4:1 against the card it sits on: WCAG 1.4.11 asks 3:1 of a graphical object that carries information, and reading a week off a row of pale smudges was a guess. It is full strength now, in the row's own ink, and it is `aria-hidden` in the same cell as the figure it repeats — decoration over a number rather than the only copy of one.
- **An app with no name is still given one.** A phone that has not reported its app inventory leaves `top_apps[].label` empty, and the stats page printed `com.android.chrome` at a parent. The rows now go through the same `prettifyPackage()` every other surface uses, so the table and the new chart say *Chrome* — and the drawing's label column, which clips to fifteen characters, is no longer filled with a package id it has to cut in half.

## [0.12.0] — 2026-12-06

### Fixed

- **A search says the app's name, and a search that found nothing says what to try next.** Typing `in:chat` narrowed the diary correctly, but the line above the results read `in com.example.chat`: the parser recorded the name it had resolved under the word that was typed (`resolved[needle]`), the summary looked it up under the package, and the lookup missed every time. `parseQuery` now records both halves of that answer — the needle exactly as typed, case and all, so two filters in one query keep their own entries, and `packageLabel`, the label belonging to the package the query actually filters on — while `in:` and `app:` go through one resolver ordered exact package, exact label, then a label that contains the needle, so the two spellings cannot disagree about which phone they mean. A search that matched nothing used to end at "No matches." and leave a parent to guess which word to remove; it now offers the smaller questions as plain links — the same words without the filters that were narrowing them, one word of a two-word query on its own, the words instead of `mode:semantic`, and always the whole diary — built by the same URL builder the pager uses, skipped when a degraded semantic search already ran as words, and deduplicated so no two links lead to the same search. `portal/test/diary-search-ux.test.mjs` pins the resolution, the offers, their percent-encoding and HTML escaping, and that a page link still carries a query like `in:Signal & "Mum"` verbatim.

- **A session in the diary says how long it actually lasted.** The timeline computed each event's `duration_seconds`, rounded it to the nearest minute — and then never drew it, so an app session left no figure on the row at all, and had the value been drawn it would have claimed two minutes for ninety seconds and "60 min" for an hour. The row now renders the duration through `accessibleDuration()` (floored, never rounded, counted in hours and days rather than a hundred minutes), pairs the compact `1h 5m` with a screen-reader-only `1 hour 5 minutes` because "one h five m" is not a duration anyone speaks, and draws nothing when there is no duration to state.
### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **The two policy editors say what they are asking for, and a bedtime that crosses midnight is a bedtime.** The limits page opened on a bare list of apps and a button, so whether the limit she saved last week was still there took adding up rows, and a screen reader's landmark list had nothing to jump to. It now says *"3 app limits set: 135 minutes a day in total"* above the list it counts, and the ticking rows live in a `<fieldset>` whose legend is *Daily limits*. On the advanced page the bedtime is its own `<fieldset><legend>Bedtime</legend>` instead of a fourth `<div class="row">` under Focus, and the pair that looks backwards is explained rather than left to arithmetic: *"Bedtime runs from 21:00 to 07:00, crossing midnight — 10 hours."* That sentence is the visible half of a rule that had to live somewhere. `readDailyWindow()` in `policy-editor.js` **accepts** `start > end` — an overnight bedtime is the normal one, and refusing it would make the only case a bedtime exists for unsettable — and refuses only `start === end`, which is either zero minutes or a whole day and leaves Android to pick one; the refusal is *"Bedtime must end at a different time than it starts"*, beside the field, with nothing signed or published. Both times blank still means "no bedtime", and half a window is now named instead of being quietly dropped by the managed block. Every number and time input in either editor carries an `aria-describedby` hint saying what it wants — the capture ranges come from the same `policy-errors.js` table the route range-checks against, so the input, the hint and the refusal cannot drift apart — and a refusal is read *before* the hint, because `aria-describedby` is a single attribute and writing it twice keeps only the last one. Nothing in the `v0.5.8` managed-device block moved: tethering, VPN, private DNS, factory-reset protection and the opaque `collection_1..7` tokens are the same fields with the same names; the bedtime pair gained a group, a hint and a sentence, and `deviceOwnerFieldsHtml` now takes the posted body as well as the document so a refused time stays in its box while the sentence explains it.

## [0.11.0] — 2026-12-06

### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **A transfer says what it is doing, and a restore code says what is wrong with it.** Exporting or importing a diary reads and writes a whole diary, spends a one-time code and can erase the phone it is standing on, and the screen reported all of it with a spinner and a sentence that simply appeared — so a person using TalkBack heard nothing between pressing the button and whatever came next, and a slow export sounded exactly like one that never started. `android/.../ui/BackupAccessibility.kt` now holds what those screens were missing. `BackupNotice` is a sentence plus a tone — working, calm, warning, failed — and `liveRegionFor` maps the tone to a live-region mode, so progress and a finished result wait their turn while a refusal and the consequence of a destructive choice (*"Import will merge the backup into this phone's current data…"*) interrupt; `BackupNoticeLine` draws it, with the spinner cleared from the semantics tree beside the words so the announcement is the sentence rather than a "progress bar" followed by one, and `BackupSection` and the child's own copy now keep their whole state in that single value so a spinner and an enabled button cannot disagree about what is running. The restore-code field moved out with it: `RestoreCodeField` carries the masking, the keyboard that cannot autocorrect a code nobody can proof-read through the mask, the `error()` description TalkBack reads on focus, and a supporting line that counts the code back as it is typed — *"5 of 10 characters"*, *"That is longer than a restore code…"* — built from the same `RestoreGate.RESTORE_CODE_LENGTH` the gate refuses on, so the hint under the field and the refusal from the gate cannot drift apart; a code still being typed is not an error, and only one that is already too long is. Every recovery control on these screens — export, import, the merge choice, the confirmation dialog's buttons, *Pair this phone again* behind its own dialog, and the child's *Save my copy of this diary* — is now a `PrimaryAction`, a `TextAction` or the new `BackupChoiceRow`: one 48dp focus stop whose words are part of the target, rather than a bare Material `Button`, `TextButton` or `Checkbox` beside a label that was a second, untappable focus stop. `BackupAccessibilityTest` reads the composables' own bodies, because this repository has no Compose test runtime, and pins the tone mapping, the hint arithmetic, the live-region and error semantics and the absence of a bare control on either screen — four negative controls were run by hand to prove the assertions bite — while `MainActivity.kt` still declares 10 functions against its detekt cap of 11.
### Added

- **The block screen asks why, in taps rather than typing.** A child who was told to ask a parent had one button and no way to say what for, so the request reached the family page as an app name and a number of minutes, and a parent deciding in ten seconds had nothing to decide with. Five chips now sit under the button — *Homework*, *Finishing a message*, *Listening to music*, *Reading*, *Almost done* — rendered as Material 3 `FilterChip`s in a `FlowRow`, so they wrap instead of clipping at 200% font scale, each on a 48dp touch floor and carrying `selected` semantics so a screen reader announces the choice; tapping the selected chip again clears it. The tapped label becomes the `note` that `rpc_request_time_v1` already accepted and that the family page prints under *They said* — no new endpoint and no new column — which is also why there is no text field: a keyboard on a screen that appears at the moment a child wants the app back is a demand for typing under time pressure. The labels are `strings.xml` resources, so a Spanish phone sends the reason the child actually tapped, and `BlockRequestReasons` holds the five in the order the card pins and trims the note to the 200 characters `time_requests.note` allows.

### Fixed

- **A second block starts from a clean screen, and a failed ask can be tried again.** `BlockActivity` is `singleInstance`, so a second block arrives through `onNewIntent` on the same instance; the figures were reset but the ask's progress was one nullable string, so *asking*, *a parent has it* and *it did not leave* were the same value, and the button stayed dead after the first request. That made `ErrorText.forTimeRequest`'s *"try again"* a lie: the one control it named could not be pressed. The whole per-block state is now one immutable `BlockSession` — the guard's facts, the chosen chip and an `AskStatus` of `Idle`/`Asking`/`Waiting`/`Failed` — so `onNewIntent` is `session = session.nextBlock(readBlock(intent))`, one assignment that cannot forget a field. A failure goes through `ErrorText.forTimeRequest` and re-enables the button; a request already in flight or already waiting keeps it disabled under the status's own verdict, because the family refuses a second open request for the same app. The intent is read as the whole truth as well: every extra now defaults to nothing rather than to the previous block's value, so a re-block cannot quote the last app's usage when an extra is missing, and a result that lands after the child has been moved to another app is dropped instead of written over the new screen. `BlockScreen` is `(state, onEvent)` — two parameters, well under the plan's ceiling of four — and the column scrolls, because five chips and two buttons at 200% font scale do not fit on a small phone and a Close button below the fold is a child trapped in an app that will not close.
- **A child's request for more time now appears on the page a parent opens first, and each answer names the app it is about.** The block screen tells a child to ask for more time; that ask could only be answered on Requests or on the phone's own page, so a parent who opened the family overview saw a family at peace while a child was waiting. The overview now leads with the waiting asks — above its own summary, and only when there is one, so an ordinary day gains no empty box. Both pages draw that section from one renderer, and each row is a landmark with a heading a screen reader can jump to ("1 ask waiting for an answer"), the app's real name, the child's own words, the amount as a spoken duration ("15 minutes", not "15 min"), and a `<time datetime>` where a relative phrase used to be. The answer buttons were "Give 15 min" and "No", repeated once per row; they are now "Approve 15 minutes" and "Deny" with spoken names that add the app and the phone ("Approve 15 minutes for YouTube on Freya phone"), because five buttons called *Approve* are a list a screen-reader or speech-input user cannot tell apart — and the visible words are the start of the spoken name, so saying what you see still works. Answering still needs no script: each is a POST form with the double-submit token and the page it was answered on, and the family overview has joined the pages that can accept that answer, so the confirmation appears where the question was rather than one page away. `timeRequestReturnTarget()` matches the overview exactly (`/f/<family>`, never `/f/<family>/reports`) and still sends anything else to Requests.

## [0.10.0] — 2026-12-06

### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **A limit is a bar now, and it measures what the sentence already says.** "Your limits" answered *how much is left?* in words only, so the question a child actually asks while watching a countdown took reading a whole line and nothing answered it at a glance. Each row now carries a Material 3 `LinearProgressIndicator` under its sentence — full when the day is untouched, empty when the budget is spent or overspent, with round caps and an eight-dp stroke so it reads at arm's length rather than as a hairline. It measures **what remains**, not what has been used, because the sentence counts the same way: 20 of 30 minutes left is two thirds of a bar, while a use-measuring bar would sit at one third beside a sentence that says two. The row is a single accessibility node (`mergeDescendants`) carrying `ProgressBarRangeInfo(remaining, 0..budget)`, so one swipe reads the app, the sentence and the percentage, instead of a second unlabelled progress widget; the sentence is set in tabular figures (`tnum`) so a countdown ticking from 10 to 9 minutes does not shift the words under the child's eyes. A rule for an app that has been removed keeps its sentence and loses its bar — there is no remaining time to draw, and a full bar under *"This limit no longer applies"* would be a claim the sentence denies. A granted request shows as well (*"Your parent added 15 min today."*), because `Allowance` had already raised the budget and a longer bar with no explanation is a bar that grew by itself. `LimitsSummary.progress()` is what a screen reader announces and `LimitRow.remainingFraction` what the bar draws, both pure and both tested (`LimitsProgressTest`); the Compose wiring — the Material 3 bar, its round caps, the merged node and the tabular figures — is read from the source by the same test, because this repository has no renderer for Compose.
- **The setup screen is four cards, and a screen reader can find its way around them.** It was one column of paragraphs on tinted surfaces: a section title was only larger type, so TalkBack's heading list was empty and a parent listening to the screen heard one undifferentiated run of sentences with no way to jump to "What is kept"; the disclosure's five lines were ten focus stops, because the bullet glyph was its own `Text` and announced "bullet" before every one of them; the consent box, its sentence and the pairing field had each been patched once already but nothing stopped a later edit from undoing it. A new `android/.../ui/OnboardingAccessibility.kt` holds the four pieces that were missing, so the next screen inherits them instead of rediscovering them. `SectionHeading` is a `Text` with `Modifier.semantics { heading() }`, which is what puts a title on the heading list a screen reader can navigate by — the size of the type is not a landmark. `WarmPaperCard` draws one sheet lifted off the page with its heading inside it. `BulletLine` clears the glyph from the semantics tree, so a list line is announced once, as the sentence. `SummaryBlock` merges its children into one focus stop and speaks the sentence `summarySpeech` builds from the same strings the block draws — a label ("App usage") gains the full stop it does not have on screen, a part that already ends a sentence keeps its own mark, and blank parts are dropped — because descendants merged by Compose alone arrive space-joined, with the sentence boundaries lost. `PrimaryAction` and `TextAction` put the 48dp floor on the control itself rather than inheriting Material's minimum-interactive size, so the floor belongs to this screen and not to whichever Material version resolves. §3 of the plan asks for exactly these three semantics; the fourth thing it asks for, that `MainActivity.kt` stay under its 11-function detekt cap, is why they live in their own file — the screen still declares 10. The card's fill is `surfaceBright`, chosen by brightness rather than by name: it is the one container role *brighter than the surface it sits on in both schemes* (near-white paper in light, a lighter charcoal at night), while `surfaceContainerLowest` is the white card in light and the darkest step in dark, so a card on it would look pressed into the page at night. `PhoneDiaryThemeTest` now measures the four colours a card can put on that surface (body ink, quiet ink, the action colour, and the failure colour) beside the pairs it already walked, and `OnboardingAccessibilityTest` reads the composable's own body — this repository has no Compose test runtime — so a lost heading, a lost merge or a bare `Button` on the setup screen fails the JVM gate instead of waiting for someone to listen to a phone.

- **A collection category is one spoken sentence, with its enable action on the same 48dp floor.** `ConsentAccessSection` drew a category as three plain `Text`s and a `Button`: a screen reader read the name, then what it records, then where it stands as three separate swipes, so the status — the one part a person needs — arrived after the listener had already moved on. Each category is now a warm-paper card whose name, explanation and state are a `SummaryBlock` spoken as one sentence, with its heading on the heading list and its action on the touch floor. Nothing about consent itself moved: the labels still come from `consentActionLabels`, which can only name an action that *enables* a category; the disclosure card still stores acceptance or nothing; and two new tests refuse a regression at both ends — the screen may not grow a control that turns a category back off, and `ConsentPreferences.setCategoryOptedIn` may not grow the parameter that would let it write `false` (`v0.5.6`'s one-way consent, enforced in the JVM gate as well as by the server). The on-device `OnboardingRendersTest` was also looking for a consent-box name the screen had stopped using two versions ago — it asked for "I understand what this phone shares" long after the label had become an agreement rather than a comprehension test, so the one assertion that guards the box's accessible name would have failed a screen that was announcing the right thing.

## [0.9.0] — 2026-12-06

### Added

- **The portal can be read on paper, in Windows High Contrast, and without motion.** The stylesheet honoured none of the three settings a reader may already have chosen, so printing a page produced the header, the theme switcher and every button in whatever colours the screen happened to be using, a forced-colours session lost the card borders and the focus ring, and any animation added later would have played for someone who asked the system not to. There is now one token for text on a filled accent (`--on-accent`, declared beside each of the five `--accent` values and measured at 4.5:1 or better by `portal/test/system-accessibility.test.mjs`; `--accent-fg` remains as its alias so nothing reading the old name changes meaning). `@media print` drops the chrome, the navigation and every form and action, prints one ink on white, refuses to split a card or a table row across a page break and repeats table headings; `@media (forced-colors: active)` names card and field boundaries `CanvasText`, the focus ring `Highlight` and filled controls `ButtonFace`/`ButtonText`, so Windows High Contrast cannot lose a boundary; and `@media (prefers-reduced-motion: reduce)` shortens animation and transition durations to a hundredth of a millisecond with no delay and disables smooth scrolling. None of it adds an inline style or fetches anything off-site: the stylesheet is still `default-src 'self'`.

### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **Every notification the phone posts reads its words from `strings.xml`.** The guard's notice, the two notification-channel names and descriptions, and the three parent updates (extra time, paused, resumed) were spelled inline in Kotlin, so the sentences a child reads on the lock screen had no single home and no test that their tone was still calm. All fifteen now live in one `notification_*` block — the words themselves are unchanged — and the Kotlin builders take them as a `ParentUpdateCopy` resolved from resources, which keeps the part that can be wrong (a pause that says 3:15 PM when the parent meant tomorrow) a pure function. `NotificationCopyTest` reads `strings.xml` itself: it fails on an exclamation mark, an alarm word ("alert", "warning", "violation", …), a sentence without a full stop, a declared string nothing reads, or a placeholder the builder does not fill.
- **A pairing code that does not work now says which character to look at, and a link fills the field.** The setup screen used to have two answers — "that code is not complete yet" and silence — so a parent who mistyped a letter was told, in effect, to re-read eight characters and try again. `PairingCode.diagnose()` names the failure instead: a code that is not finished asks for the rest of it, one that is too long says so rather than being quietly cut to twelve characters, and a character the server's alphabet cannot hold is named by position with the letter it was almost certainly meant to be — *"Codes never use the digit 1. The 3rd character is probably the letter L."* `I`, `O`, `0` and `1` are that alphabet's only gaps, so a test derives them from what the alphabet accepts instead of listing them, and the two with no obvious lookalike get the position to re-read rather than a guessed letter. Paste the whole `phonediary://pair?code=…` link into the field and the code inside it is what gets sent, with *"Code taken from that link"* underneath; a link with no code in it says so instead of reporting thirty-odd characters as too long. The field also survives a rotation now, and holds enough text for a whole link.
- **A pairing link opens the app on the code it carries.** The portal hands a parent a link, and tapping one did nothing but open the app. `phonediary://pair?code=…` is now a VIEW intent filter (VIEW, DEFAULT and BROWSABLE, so a browser will both offer and resolve it) on `MainActivity`, which is `singleTop` so a link tapped while the setup screen is already open fills that screen instead of stacking a second one on top of it — where the code would land in the copy the parent cannot see. `onCreate` reads the link that started the app and `onNewIntent` reads one that arrives later; both only fill the field, because the consent tick and the button are still the only things that can pair a phone. A link is a pointer at the right screen, never a decision about someone else's handset.
- **The phone draws edge to edge, and keeps its content out of the clock and the gesture bar.** `enableEdgeToEdge()` runs before `super.onCreate()`, so the theme's warm paper runs behind the status bar rather than stopping at a strip of the platform's own colour. A new `ui/AppSurface.kt` paints the window and insets its content once with `safeDrawingPadding()`, so every screen — including one added later — is drawn inside the window's safe area without remembering to be. `MainActivity.kt` stays at 10 detekt functions against its cap of 11: the wake-up notices and their button moved to `ui/PairedNoticeCards.kt`, which is the one stateful part of the paired screen and the one that has to keep saying a wake-up never carries a diary entry.

### Fixed

- **A restore code of the wrong length is refused by the phone, in a sentence about the code.** `RestoreGate` accepted anything six characters or longer and let the server answer, so a code that had lost a character came back as "that restore code isn't one we know" — the same sentence as an expired, spent or wrong-phone code, and no way to tell which. Restore codes are ten characters from the same alphabet as a pairing code, so the gate normalises with `PairingCode.normalize` (one alphabet, one set of fingers reading it aloud) and refuses any other length before the first call, saying how long a code is. The refusal is `PersonFacing`, so it reaches the screen as written instead of being replaced by "the backup wasn't restored".
- **The ways a restore code stops working are named, once.** The server answers an expired code, a spent code and a code that never existed with one refusal, deliberately — distinguishing them would tell a stranger which half of a guess was right — so `ErrorText.forRestore()` names all three and the single action that fixes any of them, and adds the case that had no word at all: a code restores only a file the same phone wrote. Everything else on the restore path — a session that could not be created, a rate limit, a file that is not a backup, a payload refused after the code had been spent — is still the import table's vocabulary, reached through the same function, because a second table would be a second place for the same refusals to drift apart.
### Fixed

- **A cold start opens on warm paper, not a white flash.** The window theme was the platform's default — `Theme.Material.Light.NoActionBar` with nothing set on it — so the first thing anyone saw when opening the app was a sterile white sheet, and at night a hard black, for the beat before Compose drew the warm-paper screens. `android/app/src/main/res/values/styles.xml` and `values-night/styles.xml` now paint the window, both system bars and the Android 12+ splash screen from one token, `@color/window_background`, whose two values *are* `PhoneDiaryLightColors.background` (`#F7F4EE`) and `PhoneDiaryDarkColors.background` (`#17140F`): the first frame and the first composed frame are the same colour, rather than two opinions about what paper looks like. The system-bar icons follow the window — dark on the light one, light on the night one — because those bars are paper and charcoal, not the dark bar Material's defaults assume and then draw white icons on; `windowSplashScreenBackground` is set as well, because on Android 12 and later the splash screen, not `windowBackground`, is what actually covers a cold start; and `forceDarkAllowed` is off, since the app has a real dark theme of its own and the platform's auto-dark would invert a light window into a grey-brown that belongs to neither scheme. Nothing in Compose can read `windowBackground`, so the new `WindowThemeTest` reads the resource files the way `PhoneDiaryThemeTest` reads `strings.xml`: it compares both colour resources to the Kotlin schemes (one hex cannot drift from the other), holds all five window declarations and the two bar-icon flags to the token, fails if either launch theme spells a colour of its own, and keeps `GetProvisioningModeActivity` and `PolicyComplianceActivity` on `@android:style/Theme.NoDisplay` — they answer the system and show nothing, and a painted window behind them would be a surface nobody asked for.

- **Nothing on `/demo` sends a visitor to a sign-in page.** The demo is composed from the real device page and the real stats page, so it inherited their real navigation — Home, Device status, Limits, Stats, Advanced collection, Diary — pointed at `/f/demo-family/...`, and every one of those routes is behind the session guard: someone who had installed nothing clicked *Change the limits*, *Diary* or either export button and was asked to sign in, which reads as a broken demo rather than a demo. The page a parent sees before installing anything is now self-contained. Its navigation names the four sections it actually renders (`#device-live-summary`, `#limits`, `#stats`, `#device-live-commands`); where a real family would have a control it says what that control would do instead — *"In a real family this is where you would change the limits, read the diary, or make this phone managed"*, and the same for the JSON and CSV export — and the *Will a limit hold?* fact keeps its sentence while dropping its link to an owner page that does not exist. The banner names the data as illustrative and offers the one link that does work (*sign in and set one up*), and the page carries `<meta name="robots" content="noindex">`, because invented names and numbers surfacing in a search result would look like a page about a real child. `portal/test/demo-page.test.mjs` pins that the demo has no `/f/` link, no form, no CSRF field, that every fragment it links to exists on the page, and — the other half of the contract — that the real device and stats pages still carry their real links; `portal/test/e2e.sh` now walks every `href` and `action` on the served page and fails on a 404, an anchor with no target, or any leftover family route.

## [0.8.0] — 2026-12-06

### Added

- **A parent can end one browser without ending her own.** *Where you are signed in* offered exactly one control — **Sign out everywhere** — so the safe action, ending the laptop left at work, also ended the browser being used to press it. Every other row now carries its own sign-out (`POST /account/sessions/:id/end`, CSRF-checked, the id held to the uuid shape before the RPC so a malformed one is a refusal rather than a Postgres cast error), with an accessible name that says which browser it ends: *Sign out Safari, last used 2 hours ago*. The row that *is* this browser is marked with a `Current session` badge and links to the sign-out form instead — a POST from there would revoke the row while leaving the cookie, and the next click would meet a session the server had already ended — and **Sign out everywhere** stays for "I do not recognise any of this". `/account` answers "is this the machine I think it is?" where the question is asked, naming the request's own browser beside the same badge, and falls back to *This browser* when the User-Agent is one the portal cannot identify ("Other browser — this browser" would be the page arguing with itself). A refusal comes back as a sentence on the list it came from (`?error=session-failed`, `?error=session-missing`), an ended one as `?notice=session-ended`, and `noticeSentence()` now looks keys up with `Object.hasOwn`: `?notice=` is a URL, and `?notice=constructor` used to find `Object.prototype.constructor` and render "undefined" in a green panel.

### Fixed

- **A session's start, its last use and its deadline are times a machine can read.** The session list said "3 hours ago" and nothing else, so the one question a list of browsers exists to answer — since when has this machine been signed in? — could not be asked of it: the start time was in the RPC and never rendered, and a `<time>` element was nowhere on the page. Each value is now `<time datetime="…">` with the relative words as its text, the row carries *Signed in 2 days ago* as well as *Last used*, and the passkey list's *Added* column stopped printing the provider's raw `2026-11-30 10:00:00+00`. The attribute is written by a new `isoDateTime()` in `portal/src/lib/format.js`, because `<time datetime>` has a grammar and a Postgres timestamp printed with a space is not in it — the browser drops the attribute, and the element stops saying anything a reader, a translation or a test can compare. A blank or unreadable value renders as plain text rather than `datetime=""`.

- **A passkey ceremony says it is running, and says what needs JavaScript.** Adding or using a passkey happens in the browser, so with scripts switched off both buttons were dead controls with nothing on the page explaining it. Both pages now carry a `<noscript>` that names the way out that still works — an email link or Google, both of which finish on the server — and the page that lists passkeys says the button above will not respond. While the browser's own prompt is open the region holding the button is `aria-busy="true"` and a `role="status"` line says what is being waited for: a disabled button is not re-announced, so the v0.5.3 label change reached only the people looking at the screen, and sign-in had no waiting state at all. Both are put back in each failure path, and the error sentence is written after the region stops being busy — an `aria-busy` region holds its changes back.

- **The phone's screens have their own colours now, and every word on them is measured rather than assumed.** The app drew on Material's baseline scheme, a purple-grey that has nothing to do with Phone Diary and made every screen look like a framework demo. It now draws on warm paper — page `#F7F4EE`, raised surface `#FAF8F5`, cards white, ink `#1C1B18` — with sage for actions (`#2B6A58`, 6.4:1 behind white text) and a warm amber (`#8A5A1A`) for "something is close", because a limit approaching is information and red stays reserved for a failure. At night the same identity becomes a warm charcoal (`#17140F`, surfaces `#1E1A14`, text `#EDE7DC`) with a lifted sage (`#7FC3AC`) rather than the blue-black the baseline picks. The colour literals live in one file (`android/.../ui/PhoneDiaryPalette.kt`) and the two schemes in `PhoneDiaryTheme.kt`, which is composition only. `PhoneDiaryThemeTest.kt` walks every text pair the app can draw in both schemes and fails below 4.5:1 (WCAG 2.2 AA) using the WCAG relative-luminance formula in the test itself, holds `outline` to 3:1 because it is the one grey allowed to carry a boundary, and fails if any other file in the app spells a hex colour — so a screen added later cannot quietly stop following the theme. The system's light/dark setting is still the only switch (the v0.5.1 invariant), and the schemes are built from the palette rather than from Material's defaults so the OLED and high-contrast modes land as two more declarations instead of a second palette that could drift.

### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **The limits screen says exactly what it said before, from one place.** "Your limits", "No app has a daily limit today.", "Set by your parent." and the removed-app label moved out of `LimitsSection.kt` into `strings.xml` (the row is the format string `%1$s — %2$s`), so the sentence a child reads has one home instead of being spelled inside a composable. The section now also names its colours by role — `onSurface` for the heading and rows, `onSurfaceVariant` for the "set by your parent" note — instead of inheriting them, which is what turns that note into a quieter line while the theme test keeps it above 4.5:1 on every surface it can be drawn on. Nothing a child reads changed, and the on-device test that looks for "Your limits" still finds it.

## [0.7.0] — 2026-12-06

### Added

- **A push alert to a parent has to read like a sentence, open the right page, and fit in one record.** The backend had exactly one kind of push: the content-free wake a child's phone receives, which must never carry a sentence about a child because the distributor is a third party the family did not choose to trust with content. A parent-facing alert is the opposite — it exists to say what happened — so it now has its own contract in `supabase/functions/_shared/push-copy.js` instead of sharing a payload helper with the wake. Three kinds are defined and nothing else compiles: a time request (*"Zoë's phone asked for 15 more minutes of Chrome."* → `/f/<family>/requests`), a reached limit (*"… reached today's limit for YouTube."* → `/f/<family>/devices/<id>`), and a phone that has gone quiet (*"Nothing has arrived from the old phone for 3 days."* → the same device page). Every sentence is plain, ends in one period, carries no exclamation or alarm word, and does not accuse: silence means off, out of signal, or the app was removed, and the copy says "nothing has arrived" because the server cannot tell those apart. The link is always a *relative* portal path — never an absolute URL, and family and device ids are held to a plain-identifier alphabet so a stored value cannot walk out of `/f/` — so a push cannot choose a host. The whole payload is measured against 3072 UTF-8 bytes (a WebPush record is 4096; the aes128gcm header and frame take 103), and an over-long sentence is shortened on a code-point boundary with an ellipsis — body first, then title, never the link or the tag. Names drop control characters, bidi overrides, quotes and backslashes before they are measured, so the byte count is the count on the wire. `deliverParentAlert()` sends the copy through the same single POST path as a wake, with `Urgency: normal` and a one-hour TTL rather than the wake's `high` and fifteen minutes. The device wake is untouched: `WAKE_PAYLOAD` is still exactly `{"v":1,"t":"sync"}`, and `supabase/functions/_shared/notify-push-copy.test.mjs` (run by `tools/test-functions.sh`) pins that the two payloads share no field.
- **A phone's page now answers the three questions a parent opens it with, at the top.** It used to open on one line — model, policy pill, "last check-in 3 minutes ago" — and leave the rest scattered: the phone's own time zone was inside the collapsed *Phone details* drawer even though it decides which calendar day every figure on the page is filed under, and "will a limit actually hold?" was five sections further down, under the pause controls. Those three are now a description list (`<dl class="facts">`) directly under the name: *Last check-in*, relative with the absolute time in the phone's own zone on a `<time datetime>` element; *Its own time zone*, claimed only when the phone has reported one, so a phone that has said nothing reads "not reported yet — days are counted in UTC" rather than having the portal pass UTC off as its zone (`deviceTimezone()` still falls back to UTC so the day arithmetic works); and *Will a limit hold?*, which is managed-phone versus not-managed with the link that explains or fixes it. The same element is what the fifteen-second `/live` refresh replaces, and the page and the fragment had drifted: only the page rendered the enforcement and collection warnings, so a phone page left open quietly lost both on the first tick — and its summary was a different summary from then on. Both now come from one renderer (`deviceSummarySection()`), and the notices that depend on RPCs the fragment does not run (capability warnings, collection gaps, the enforcement warning) sit outside the replaced element, where a refresh cannot erase them. `portal/test/device-summary-danger.test.mjs` compares the page's facts to the fragment's byte for byte and pins the placement.
- **Every action that ends a phone's place in the family is in one labelled Danger Zone.** *Remove this phone from the family* was a `<details>` nested *inside* *Start over on this phone*, so a parent who opened the erase confirmation read a second action's consequences in the middle of it, and both sat a half-screen below "Pause for 15 minutes" with nothing but a border colour between an ordinary control and an irreversible one. All three now live in `<section id="danger-zone" class="panel danger">` with a *Danger Zone* heading, ordered by what they cost: stop managing (Device Owner offboarding, typed `UNENROLL`, offered only when the phone reports that it is managed), remove (typed `REMOVE`), and start over (typed `RESET`, last because it is the one that destroys the diary on the phone). Each is its own disclosure with its own word, so no destructive action is one click from the page, and a revoked phone gets no zone at all — every control in it would target a phone that no longer receives commands, and the summary already says it was removed. `POST /sync`, `check_update`, the restore-code form and its CSRF token, and every typed confirmation are unchanged.

### Fixed

- **A blocked push endpoint is refused before any encryption work, not after it.** `deliverWake()` built its headers and ran RFC 8291 — generating an ECDH key pair and importing the user-agent key — *before* `validateEndpoint()` was asked whether the URL was allowed at all, so a stored endpoint pointing at `169.254.169.254` or a private range still cost a key pair on every attempt; the comment sitting above that code already claimed the opposite. Validation now runs first, inside the same `try` so the failure shape is unchanged, and `notify-push` additionally preflights each stored endpoint through `preflightTarget()` so a refusal is recorded as a failed attempt — counting toward the five failures that disable a gone distributor — without loading a key or building a request. The ordering is proved from outside rather than by inspection: an unusable key pair paired with a private endpoint reports the endpoint, not the key, and a valid pair against a public endpoint still encrypts. `ssrf_test.mjs` grew the same assertion for `deliverWake()` itself.
- **A refused policy comes back as the page you were editing, with your numbers still in it.** Out-of-range capture intervals were already refused rather than quietly saved, but the refusal itself was still wrong in three ways: it always re-rendered the *limits* page even when the form was the advanced collection editor, so the parent lost the page she was on; it rendered every problem as one paragraph at the top, an eye-line away from the field that produced it; and it rebuilt the form from the last published revision, so the value she had just typed was replaced by the old one while the sentence complained about the new one. `POST /policy` now settles which half of the editor it is from (`section`, and a filled `raw_body` is an advanced edit) *before* it validates anything, re-renders that half, and hands it the document the form built plus the body it posted: valid intervals, app rows, the managed-device block and the raw JSON box all come back as she left them, each refused interval is marked `aria-invalid` with its own sentence beside the input (`policy-errors.js` problems carry the `field` they came from), and the stale-token and unchanged/success redirects go back to the same half instead of always to `/policy`. A signing failure or a server rejection no longer offers a link that would reload the stored revision — the form is already there with her values, so the retry is pressing Publish again. `portal/test/policy-requests-capture-ux.test.mjs` pins the advanced-page return, the typed value, the field sentence, the device-owner block, and the raw box; `portal/test/e2e.sh` proves the 400 live and that nothing was published.
- **Answering a child's request takes you back to the page you answered it on, and says what happened.** Approving or denying was always a redirect to the family overview — a page that lists no requests and shows no confirmation, so the parent who had just granted half an hour had no way to tell it had worked, and one who answered from the phone's own page lost the phone. Both forms now carry `return_to`, and the route resolves it through `timeRequestReturnTarget()`: only Requests or that family's asking-phone page can be a destination, anything else (including an off-site or another family's path) falls back to Requests. The redirect carries one flash — `?notice=time-request-approved` or `?notice=time-request-denied` — and both pages render it (`Time granted. Her phone adds the minutes on its next check-in.` / `No time added. Her phone keeps today's limit for that app.`). An expired token goes back to the same page with the expired-form sentence, and the RPC-failure page's "Try again" points there too. Commands use the same single-flash vocabulary (`?notice=command-sent`), with the older `?ok=command` links still recognised.
- **A capture setting says whether it saved, in place, instead of failing into a dead end.** `POST /capture` answered a refused retention change or app block with a 400 page: the parent lost the phone's page and the controls the failure was about, and an accepted change answered with a bare redirect that said nothing. A save now redirects with `?notice=capture-saved` and a refusal with `?error=capture-failed`, and the phone's page carries one sentence for each (`Capture settings saved. The phone applies them on its next check-in.` / `That capture setting was not saved. Nothing changed; try again.`). `flashPath()` keeps exactly one flash on the redirect, so a stale confirmation cannot sit beside a fresh refusal.
- **A phone whose carrier stripped its preloads no longer reports "controls remain closed".** *Device management* closes every managed control whenever a policy check cannot be read, and on the moto g stylus (2025) it listed sixty-nine `suspended:<package>` failures — exactly the sixty-nine packages that appear under `pm list packages -u` and nowhere else: the stripped YouTube, Gmail, Chrome, Maps, Photos and Motorola/TracFone preloads the phone shipped with. The status reader asked `isPackageSuspended` about every entry returned by `getInstalledApplications(MATCH_UNINSTALLED_PACKAGES)`, which includes packages uninstalled with their data kept, and Android answers each of those with `NameNotFoundException`. An absent package is not an unreadable policy, so suspension is now asked only about packages the platform reports as installed for the user (`ApplicationInfo.FLAG_INSTALLED`), and "no such package" reads as "not suspended" — while a genuine refusal (`SecurityException` or any other failed read) still closes the screen. The same distinction now protects offboarding: a package that is not installed can no longer enter the baseline ledger, and the restorer skips such a baseline instead of replaying a suspension whose read-back can never match, which is the mismatch that would have kept the Device Owner in place forever. `PackageSuspensionTest` pins the absent-versus-refused split and the suspended baseline.
- **A list of unreadable checks stays readable.** The status screen printed every failed check on one line, which for a large inventory is a paragraph of package names long enough to swallow the screen it is explaining. It now names the first ten, then how many are left and which classes (the text before `:`) they belong to, so the count still says what kind of read failed. `UnavailableChecksTest` pins the boundary and the summary.
- **An exported diary opens in Excel as the diary, and the file it saves is named safely.** A CSV carries no encoding of its own, so Excel reads it in the machine's legacy encoding unless a UTF-8 byte-order mark says otherwise: a phone called "Zoë" arrived in the spreadsheet as "ZoÃ«", and the one place a parent opens the diary as a table was the one place it looked corrupted. Both copies now begin with `\uFEFF` — `toCsvFile()` in `portal/src/lib/export.js` for the parent's download, `DeviceExport.build()` for the copy the child saves. The mark is part of the *body*, not something the response adds afterwards, so the manifest's SHA-256 still covers the bytes actually served and `sha256sum` on the saved file agrees with the `x-manifest-sha256` header; for the child's file it rides on the manifest line, which is the line a reader strips before hashing, so "strip line one, hash the rest" still works. The JSON export deliberately gets no mark: RFC 8259 forbids one. The phone's copy also uses the parent's filename rules now (`DeviceExport.fileName()`) instead of the local-time `phone-diary-2026-12-06T0922.csv` it used to suggest: a nickname is folded to plain ASCII ("Zoë" is "Zoe", not "Zo"), every run of anything else becomes one dash, the dashes at either end are removed so a name cannot begin with "-", and a nickname that is only punctuation falls back to "device" — so `../../etc/passwd` names the file `phone-diary-etc-passwd-…`, and the value in `Content-Disposition` is always plain ASCII with no quote, path separator or control character to break the header. The phone's exporter also applies the portal's spreadsheet-formula rule (`=`, `+`, `-`, `@`, tab and carriage return) rather than only RFC 4180 quoting: the child's copy is opened in the same spreadsheet the parent's is, and it was the half that could still execute a notification body. One file of vectors, `android/app/src/test/resources/export-parity-vectors.json`, is read by both `portal/test/export-parity.test.mjs` and `DeviceExportParityTest.kt`, so the two exporters cannot drift apart without one of those tests failing; `portal/test/e2e.sh` checks that the served bytes begin with `EF BB BF`, that the JSON does not, and that the live filename is the safe shape.

## [0.6.7] — 2026-12-06

### Added

- **A pause is a length of time, picked in one motion.** *Pause and bonus time* offered one button that always meant an hour, whatever the parent had in mind — dinner, a homework window, the rest of the day. It now offers 15 minutes, 30 minutes, 1 hour and *Until tomorrow (24 hours)* in a plain `<select>`, with no JavaScript and no second field to get wrong, and *Resume*, *bonus time* and the signed app-update check are separate forms rather than options in one menu that had to mean different things depending on what else was filled in. The phone has always ended a pause at the command's own `expires_at` (`CommandApplier.applyPause`), so the preset becomes the command's `p_ttl_seconds`; `pauseTtlSeconds()` in `portal/src/lib/portal-controls.js` owns that conversion and clamps it to the 60–86400 seconds `rpc_issue_command_v1` accepts. A bare `kind=pause` from an old form or bookmark still means an hour. The panel also says what a very short pause can run into: if the phone does not check in before the time is up, the command expires without ever pausing anything, which is why the page reports the command's state rather than claiming the pause is in force.
- **The "named by the phone" pill explains itself, without a mouse.** A child can rename her own handset, and the parent must not have to guess whose word "old phone" is — but the explanation lived in a `title` attribute, which is reachable by a mouse and by nothing else: no keyboard focus, no touch, no screen reader. It is a `<details><summary>` disclosure now, rendered after the heading rather than inside it (`<details>` is flow content and a heading accepts phrasing content), so opening it says "the child renamed this phone — it is the name they chose, not one you set". `portal/test/theme-invites-controls-a11y.test.mjs` pins the markup and the placement.

### Fixed

- **A refusal no longer arrives in the same green panel as a success.** Every post-redirect sentence already carried a tone, but two of them did not use it: a home that failed to save (`home-failed`) and a home form that expired (`home-expired`) both rendered as an ordinary confirmation, so "That did not save. Try again." arrived looking exactly like "Home is set." Both are now errors (`role="alert"`), and the phone's page announces an accepted revision as a `role="status"` rather than as an unlabelled paragraph — a success that interrupts a screen reader is the same noise as a failure.
- **An expired form returns to the page it came from, and says nothing changed.** Every mutating form carries a double-submit token, and a tab left open long enough outlives it. The answer used to be a 400 page rendered from the POST — which a reload re-posts — or a silent bounce: removing a phone, changing what is collected, sending a command, and answering a child's request all returned to a page with no explanation, and *Get a pairing code* rendered the overview with an **empty device list**, dropping every phone the family has. All of them now redirect to the page the form lives on with `?error=session`, resolved through one allowlist (`formErrorSentence()` in `views.js`) so a URL cannot put words on the page, and that page announces it with `role="alert"`. The resolver lives next to the sentences rather than in `index.js` because `index.js` starts a server at import time and cannot be tested.
- **Changing the theme no longer throws the parent back to the portal home.** The four theme links in the header carry no `back` — the layout renders them on every page and does not know the path — so a switch always landed on `/`, and a parent reading a phone's diary lost her place to a colour change. The return address is now the request's `Referer`, and only after `themeBackTarget()` has proven its origin is this portal's `publicBaseUrl()` and that it is not the theme route itself (a switch that redirects to a switch). An explicit `&back=` still wins and is held to the same rule; an off-site one is dropped and falls back to the validated referer, never to the attacker.
- **The reports page can look at a fortnight, a month, or a quarter, and the diary has pages.** The reports table was seven columns and nothing else: a parent comparing a school term with a holiday week had no way to ask for the longer view, and the seven days were not even hers to choose. Four links now sit above the table — 7, 14, 30 and 90 days — each one a plain `?days=` address with `aria-current="page"` on the one on screen, so the window works with scripting off, can be bookmarked, and survives being sent to another parent. The axis is generated for whichever window was chosen, in the same phone-local zone, and an unknown value (`?days=8`, `?days=abc`, a repeated parameter) falls back to seven days rather than an error page. The diary got the other half of the same problem: it rendered up to a hundred notification cards on one page with no way to reach the rest, and its search box existed only *after* a search had returned something — so a parent opening an empty or untouched diary had no way to search at all. The box is now always on the page (empty diary, zero results, and a page past the end included), and entries page through `?page=` with `Newer entries`/`Older entries` anchors, twenty-five at a time. While a search is running the page number belongs to the results, since those are what she is reading; the digest below stays on its first page rather than answering a number nobody aimed at it. Search results carry their query into the next page, state their range (`60 matches, showing 26–50`), and a bookmark past the last page says so and offers the last one instead of claiming sixty matches over an empty list. `portal/test/timezone-reports-search-ux.test.mjs` pins the window links, both pagers, the always-visible box, the three empty states, and the `--accent-fg` contrast pairs.

### Fixed

- **A diary search no longer waits out a model that is not running.** Semantic search asks Ollama on this host for an embedding, and Ollama that is stopped does not answer — it refuses the connection or holds it until the client gives up. Every search therefore paid the full eight-second timeout before falling back to keywords, and a parent waited seconds for a feature that was never going to work. `embed.js` now remembers a failure: a timeout, a refused connection, a 5xx, or a vector of the wrong width starts a sixty-second cooldown, and during it a search answers `null` immediately (`embed()` returns in under a millisecond) so the page renders with its lexical results and the existing "semantic search is unavailable" notice. The interactive budget is its own 2500 ms ceiling — `EMBED_SEARCH_TIMEOUT_MS`, enforced with an `AbortController` — because a search box is a request someone is standing in front of, while a batch job keeps the longer timeout. The ceiling also fixed the opposite bug: `fetch` has no timeout of its own, so a hung model could hold a page render until the operating system gave up.
- **A button in dark mode can be read.** Primary buttons and `.button` links put `color: #fff` on `--accent`, which is a deep green in the light theme (5.9:1, fine) and a pale mint in the dark and OLED themes — where white text sat at 2:1, which is not "low contrast" but "invisible". Text on an accent fill now uses `--accent-fg`: white in `:root`/`theme-light`, `#0b1f19` in the dark, OLED and `prefers-color-scheme: dark` blocks (8.4:1 and better). The token is asserted in every theme block, and each pair is checked against WCAG AA arithmetic in the test file rather than by eye.

- **The phone's own receipt worked out "today" from the wrong midnight, and its cap threw away the newest line.** The child's *what has been recorded* list derived the start of the day as `now - (now % 86_400_000L)`, which is midnight in UTC — in California, five in the afternoon the day before. A receipt opened at 23:57 therefore counted only the seven hours since then and silently dropped the morning, on the one screen a child uses to check what her family knows, so the list disagreed with her own memory of the day. "Today" is now the local day containing the instant being read (`atStartOfDay(zone)`, which also does the right thing on the two days a year when a zone's midnight is skipped or repeated), and the zone is a parameter so a rollover can be tested without a device. The 300-entry cap had the same mistake pointing the other way: the list is read newest-first and the new record was appended to its end, but eviction removed from the head, so once the log was full every write kept the new line and discarded the line before it. A full receipt ended up holding the 299 oldest records and the newest, with everything in between gone. Eviction now sorts oldest-first and slices the tail, so what survives is what happened most recently. `ChildTransparencyCopyTest` pins both edges of a Pacific day read at 23:57, a Chilean day whose midnight does not exist, and the whole surviving window after four hundred writes.
- **A phone that had been quiet read "1 hours", and a day of quiet read "24 hours".** The setup screen's sentence was assembled from a bare hour count, so a phone ninety minutes behind said "1 hours", and one that had been off overnight asked the reader to divide 24 by 24 before learning it had been a day. Lengths are now said the way a person says them — 1 minute, 59 minutes, 1 hour, 23 hours, 1 day, 2 days — rounded down, because twenty-three hours and fifty-nine minutes is not a day. The block screen's own failure table (`ErrorText.forTimeRequest`) is written and pinned alongside it: a request for more time that cannot be sent says why in words a child can act on — offline, refused, too slow, already waiting, too long a note — and every branch says the limit still applies, so a failed request can never be read as permission. Nothing in it repeats a `PT…` code, a host name, or the platform's `connect timed out`.
- **A phone's own timezone now decides which day a parent is looking at.** The portal read a device without its `timezone` column, so every page that says "today" — the device page, its live refresh, and the diary's "yesterday" — quietly used whatever zone the server ran in, and the reports page built its seven date columns with `toISOString().slice(0, 10)`: the UTC date. At 16:02 Pacific that is already tomorrow, so the newest column asked for a day the phone had not reported, the day it *had* reported fell off the table, and a phone that had recorded 2h 15m that morning showed as silent. Both device reads now include the zone, and `deviceTimezone()`/`familyTimezone()` accept a zone only when `Intl` recognises it — an OEM report like "Pacific Time" now falls back to UTC instead of taking the page (or the diary's date parser) down. The reports axis is generated by `reportDates()` from `formatToParts()` in the family's zone and counted back on a calendar, so a daylight-saving change can neither skip nor repeat a date. The two URL parsers the window switcher and pagination will use are added alongside them: `parseWindowDays()` resolves `?days=` to one of 7/14/30/90 and `parsePageParam()` resolves `?page=` to a plain positive integer, with anything else falling back to the default. `portal/test/timezone-queries-reports.test.mjs` pins the late-evening Pacific case, both 2026 DST switches, a year boundary, the clamps, and the projections.
- **A restore code is never carried in a URL.** *Generate a restore code* redirected to a page whose address was `…?restore=<code>&expires=…`, which put a live one-time credential in the Location header, in the browser's address bar, and in the history of whatever device the parent used — and a restore code is enough to take a phone's diary back. The POST now parks `{code, expiresAt}` in a two-minute `HttpOnly`, `SameSite=Lax` cookie (`pd_restore_code`) scoped to that one device's page and redirects without it; the page reads the cookie once and expires it, so it is shown once whether the parent arrives by click or by reload. A `?restore=` in the URL is ignored rather than rendered. The cookie payload's shape lives in the new `portal/src/lib/portal-controls.js` — `index.js` starts a server at import time and cannot be unit-tested — so a malformed, truncated or tampered value renders nothing instead of half a code.
- **Creating an invite redirects, instead of re-issuing on reload, and an existing parent can accept one.** *Create an invite link* was rendered by the POST response: reloading the page repeated the POST, issuing a second invite and silently cancelling the one the parent was still copying, and the page it rendered had no device usage so every phone appeared to have no data. The POST now issues, parks the token in a two-minute `HttpOnly` cookie (`pd_invite_created`) and answers `303` to the family overview, which reads the cookie once and rebuilds the link from the current public base. Separately, an account that already belongs to a family is sent to its own overview by `/start`, so an invite link (`/join/:token`) parked the token in a cookie and then appeared to do nothing at all: it now answers with a confirmation page whose button is a POST, because adding an account to another family is a change that a prefetcher or an embedded link must not be able to make.
- **One household's phone no longer renders under another household's name.** A parent can belong to more than one family — the portal has a chooser for exactly that — and row-level security then lets her read a phone in either one. *Fully managed* and the Device Owner page read the device by id alone, so `/f/<this family>/devices/<the other family's phone>` rendered the other child's handset under this family's name, navigation and controls: a page inviting a parent to factory-reset, or to read the status of, a phone that is not this household's. Both pages now resolve the device inside the family named in the path (`deviceInFamily()`) and answer `404` when it is not there, the same rule every other device route already followed. `portal/test/device-family-scope.test.mjs` holds the rule for every `/f/:familyId/devices/:deviceId…` page — including any added later, which the test discovers rather than remembers — and `portal/test/e2e.sh` proves it live with a parent who is a member of two households and a phone in each.
- **An interval the phone cannot use is a form error, not a quiet save.** The capture editor renders `min`/`max` into its inputs, and the route that accepts them checked the app rows first and returned on *their* problems before it ever read the capture fields — so an out-of-range screen-text, app-open, usage or check-in interval was dropped from the policy and the page said the policy had been saved. A shorter interval than the phone allows therefore looked like it had taken effect while the phone kept the old one. Every field is now read before the form stops, and a refused value names the field and its range in a sentence a parent can act on ("Screen text interval must be between 5 and 600 seconds"). The ranges live once, in `portal/src/lib/policy-errors.js`, against the phone's own `CapturePolicy` bounds, and a unit test renders the editor and checks each input against that list — so the form and the check can no longer disagree.
- **Publishing gives up waiting for the signing function instead of spinning.** `sign-policy` runs beside the portal in the same project, so its normal answer is milliseconds; a stopped container left the publish waiting with no limit, and a parent cannot tell a hanging form from a saved policy — the phone keeps the limits she believes she replaced. The call is bounded at ten seconds (`POLICY_SIGN_TIMEOUT_MS`) and a timeout has its own sentence, saying plainly that nothing was published.

## [0.6.6] — 2026-12-06

### Fixed

- **A phone whose batch was only partly stored no longer stops recording.** The upload queue advanced only when the server accepted every event in the envelope, but `accepted` counts the rows it actually inserted: a replay of an event it already had, an app the parent blocked, and a malformed or too-old event are reported separately, as `rejected` or `blocked`. One such event anywhere in a 500-event batch therefore held the whole queue — every check-in re-sent the same events, the server discarded them again, and the diary stopped growing while every screen still said the phone was set up. The queue now advances by what the server has finished with, stored or discarded for good (`accepted + rejected + blocked` accounts for the whole batch), which also recovers the documented crash case where the app was killed after the server's 200 OK and before the trim: those events come back as replays and are settled instead of being retried for ever. A server old enough not to report rejections still drops only what it explicitly accepted, and the location sample that rides in the envelope but never in the queue can no longer take a stored event out of it.
- **A change to how often the phone checks in now takes effect on the next check-in.** `rules.capture.sync_minutes` is only learned inside a sync pass, and nothing re-armed the periodic request the app had scheduled at first launch or at pairing — so a parent moving a phone from every four hours to every fifteen minutes waited out the four hours, which on the parent's page is indistinguishable from a phone that stopped. Both places a policy is applied — the pass itself and the `policy_refresh` command — now re-arm periodic sync when the stored cadence changed, and only then: a refused policy stores nothing and leaves the schedule alone, while one that was saved before a failed acknowledgement still re-arms.
- **A day's usage now begins and ends where the child's day does.** The phone asked Android for a daily summary and then filed it under a date it worked out from a different clock, so a check-in just after midnight could name yesterday and a check-in while travelling could name the wrong day entirely. Worse, the platform's own daily buckets start at a boundary it chooses rather than at the child's midnight, so a "today" total could include hours that were already yesterday's — and the parent's chart went up by time nobody had spent that day. The window is now derived from the instant being reported (`now.atZone(zone).toLocalDate().atStartOfDay(zone)`, which also does the right thing on the two days a year when a zone's midnight is skipped or repeated), and foreground time is summed from the platform's activity transitions and clamped to `[startOfDay, now]` instead of trusted as a pre-totalled bucket. A session that began before midnight is credited from midnight, one still running at check-in is credited up to it, and a pause with no resume in front of it is credited nothing rather than guessed. `CapabilitiesUsageAndBackupUxTest` pins the twenty-three- and twenty-five-hour days, a check-in from Tokyo that belongs to the next date, and the clamping at both ends.
- **An app that renames itself no longer keeps its old name on the parent's list.** The inventory fingerprint — what tells the phone "this is the same list, do not upload it again" — hashed the package name, the version and the system flag, and skipped the label, which is the only field a parent actually reads. An app renamed by a locale change or a store listing rename therefore looked unchanged to the phone, and the portal showed the old name until some unrelated field happened to move. The label is part of the hash now.
- **Updating an app is one line in the diary, and uninstalling it still says what it was called.** Android reports one update as three broadcasts — the old copy removed, the new one added, and finally a replacement — and the phone recorded the first two as well, so a routine patch appeared as an app leaving, being installed, and then being updated. Only the replacement is recorded now, and the two halves that say "replacing" are dropped instead of being filtered later. A removal also carries nothing but a package name, and by the time it arrives the package manager will not answer for it, so every uninstall was written down as `com.example.whatever` — the one thing a parent cannot read. The inventory pass now remembers every installed app's label in the same `inventory` preferences it records what it uploaded, and a removal falls back to the remembered name.
- **Saving a backup no longer empties the file it was about to fill.** Opening the document a person picked for writing truncates it, and the export used to open it before it had sealed anything — so a failure while sealing (no identity to carry, a key the server would not release) cost her the copy that was already there and left her with neither. The container is now built in a scratch file under the app's cache, deleted in a `finally`, with anything a killed process left behind swept on the next export, and the destination is opened only once the container is complete. Import failures are phrased by `ErrorText` now rather than shown as whatever the platform said — `open failed: ENOENT (No such file or directory)` is not something a parent can act on — while the restore path's own refusals, including the one that says the one-time code has been spent, are passed through word for word.

## [0.6.5] — 2026-12-06

### Fixed

- **The sign-in page can only say what the portal wrote.** The page reflected `?notice=` and `?error=` straight back at whoever opened it, so a link someone else wrote could put a sentence of their choosing on the real domain — a convincing *"your session ended, sign in again here"* is a phishing page that is genuinely on the portal. Both keys now resolve through static allowlists (`portal/src/lib/sign-in-flash.js`) and an unknown one renders nothing at all. The provider's own error text no longer reaches the page either: the callback maps GoTrue's `error_description` onto one of those keys and logs the original, so a parent reads *"That sign-in link has expired. Links work once and only for a short time"* instead of *"Email link is invalid or has expired"*, and an unclassifiable mailer failure says *"Could not send the link"* with the route that still works instead of appending whatever the provider said. The refusal is also announced to a screen reader now (`role="alert"`), and a notice is a status rather than an alert.
- **A magic link built behind more than one proxy is an address a browser can open.** `X-Forwarded-Host` and `X-Forwarded-Proto` arrive comma-separated when a tunnel forwards to a reverse proxy (`portal.example.com, internal:8090`), and the portal used the whole header, so every link it emailed pointed at `https://portal.example.com, internal:8090/auth/callback`. The first entry is the one the client-facing proxy wrote, and it is the one used now; a protocol that is not `http`/`https` falls back to `https`, and a forwarded host carrying anything that is not host syntax is ignored in favour of the request's own `Host`.
- **Signing in brings you back to the page you asked for.** A bookmark to a device page, or a link to a report, sent a signed-out parent to `/sign-in` and then dropped her on the portal home, where the page she wanted is not. Every signed-out redirect now parks the relative path in a ten-minute `pd_return_to` cookie (`HttpOnly`, `SameSite=Lax`) and the first successful sign-in returns there — including the browser-driven fragment and passkey flows. Only `safeReturnPath()` decides what may be stored: one leading `/`, no backslashes, no control characters, at most 512 characters, checked as received and percent-decoded, so `//evil.com`, `https://evil.com` and `/%2F%2Fevil.com` are refused and sign-in falls back to `/`. Paths that are part of signing in (`/sign-in`, `/sign-out`, `/auth/*`) are never a destination.
- **A screen capture no longer says everything twice.** Accessibility trees repeat themselves: a button carries its label in both its text and its spoken description, a list row's container repeats the title its child already published, and a screen's root repeats its own heading. Since a capture is capped at 2 KB, that repetition spent half the budget on a screen the parent then read twice. A value identical to the one appended immediately before it is now taken once. Only *consecutive* repeats are dropped — two people in a group chat can both be called *Mum*, and a message can repeat a word — so the buffer compares against the previous value, never against the whole capture. A node with no text also no longer contributes the padding a widget put there for a screen reader, including a non-breaking space.
- **A capture that reaches its limit no longer ends in half an emoji.** The 2 KB cap counts UTF-16 chars, and an emoji, a flag, or a character from most non-Latin scripts is two of them; cutting between the halves left a lone surrogate, which JSON encoders turn into `�` and stricter readers reject outright — a corrupt row instead of a short one. The cut now steps back one character when it would land inside a pair, so a truncated capture is always valid UTF-16. Both changes live in `ScreenText` (`Gatherer` for the walk, `cutAt` for the cap) and are pinned by `GuardDialerHeadsUpAndScreenTextTest`, which cuts an emoji string at every possible length.
- **A limit update the phone refuses is now said out loud, on the phone as well as the parent's page.** The phone has always acknowledged a refusal to the server, so the portal could explain it — but the phone's own screen said nothing, and a policy refused every fifteen minutes looked exactly like a healthy phone. The setup screen now says that a new copy of the limits arrived and this phone would not accept it, that the limits already on the phone still apply, and, when the family's signing key has changed, that pairing the phone again is the only fix. The parent's copy is no longer a bare reason code either: every refusal the phone can send is translated into a sentence with an action — an unreadable signature, one that does not match the file, a missing one, a changed key, or a phone that could not switch on the management rules that came with the policy. That last case previously put a platform exception's message where a reason code belongs; it now reports a stable `hardening_failed` code with the detail after it for the log, and the portal keeps the detail out of the parent's sentence.
- **Pairing a phone again leaves nothing of the previous family behind.** A re-pair already cleared the stored policy, granted bonus time and the usage ledger; it now also clears a parent's pause, the queue of events waiting to upload, and the child's own capture receipt. Left behind, those kept an app blocked because a stranger had paused it, sent one household's diary into another household's page, and showed the child a receipt for a family they had left. The wipe runs only after the new enrollment is saved — a pairing that fails part-way leaves the previous enrollment whole, the same rule the Keystore migration follows — and before push registration, because a push wake-up can start a sync immediately and that pass must not find the old queue. The trusted-clock anchor is deliberately kept: it is what makes a pause deadline survive a clock change, and re-pairing must not be able to reset it.

## [0.6.4] — 2026-12-06

### Fixed

- **Signing out takes a click again.** The header's *Sign out* was a plain link, and a link is a GET: a browser prefetcher, a link scanner, a bookmark sync, or any page that could embed `<img src="/sign-out">` fired it with the parent's cookies attached and ended the session with no click at all. It is now a small form that posts the page's double-submit token. A GET to the same address renders a confirmation page instead of acting, a POST whose token does not match is refused with a sentence that says nothing was signed out — the session is left intact — and only a real press revokes the row, revokes the token and drops the cookie. The route reads the cookie without loading a session, so signing out still works when the sign-in service does not answer.
- **Google sign-in explains itself when scripts are off.** The last step of that flow happens in the page, so a browser with JavaScript disabled sat on *"Signing you in…"* forever. The page now says the step needs JavaScript and offers the path that does not: a fresh email link, which is finished on the server.
- **A page that is missing, or that broke, now says what to do next.** A 404 answered "No such page" and a 500 answered with a reference id, and both then offered a single link home — which is no answer at all to the parent whose bookmark outlived a phone, or whose page failed halfway through. Both now say what is likely true (the link is out of date, the phone or family was removed) and offer the destinations that still work: sign in, your families, your account. The 500 keeps its reference id so a report can be traced to one log line, offers a reload only for a GET, and points at signing in again — a session the portal no longer honours is the usual cause. The 404 reads the session cookie without loading a session, so a mistyped address never becomes a database query.
- **A short outage of the sign-in service no longer signs a parent out.** Refreshing an expired session treated every failure as a refusal: a token Supabase would not accept and a server that never answered both deleted the cookie, so a blip signed every parent out of her own portal — and on the passkeys page it raised a 500 instead of the page's own *"Passkeys are temporarily unavailable"* notice. A refresh now says which of those happened; only an explicit refusal ends the session, while a transport error, a rate limit or a 5xx leaves the cookie alone and the next request tries again.
- **A restore can no longer burn a parent's one-time code for free.** The code is spent the moment the server releases this phone's backup key, so everything the file itself declares — that it is a Phone Diary backup, which format it uses, which mode it is sealed in, how large it is — is now checked before the code is named to the server. A text file, a backup from a newer format, a passphrase-locked backup or a truncated download is refused with a sentence that says nothing was used.
- **A restore reads the backup once.** The digest the server checks and the bytes that are decrypted are now the same read, so a document provider that swaps the file between two reads cannot have a registered hash compared against different content.
- **A backup that fails verification leaves the phone exactly as it was, and says so.** Decryption, schema, package-name and device-identity checks all run before a single preference is cleared; when one fails, the message states plainly that nothing on the phone changed and that the restore code has been used, instead of inviting a retry with a spent code.
- **Every teardown now runs on the IO dispatcher, not on whatever thread happened to call it.** Clearing every preference file, deleting the databases and files directories, and dropping the pairing are blocking file work: a reset's teardown was running on a worker's compute dispatcher, and export/restore relied on their caller having chosen a background dispatcher at all. Export, restore and the `reset_device` command now each dispatch their own teardown to `Dispatchers.IO`.
- **The restore code field is masked, and the keyboard cannot rewrite it.** A restore code is a one-time credential a parent reads aloud, so it is typed as a password: masked on screen, with suggestions and autocorrect off — the two things that would otherwise replace characters behind the mask — and cleared from the field after a successful restore so a second tap cannot read as a bug.
- **A pause no longer takes the phone away on a Samsung handset.** Pausing *everything* is supposed to mean *everything except a phone call*, but the list of apps a pause may never block only knew AOSP and Google spellings of the dialer. A Samsung phone answers "dial" with `com.samsung.android.dialer` and draws the call screen in `com.samsung.android.incallui`, so both were blocked: the Phone app opened onto the block screen, and answering a call raised it over the live call. The guard now asks the device which apps place and answer calls — the telecom default dialer, every app that handles a dial intent, and the system's in-call screen — and never blocks those, on either the overlay path or the Device Owner suspension path. The fixed list stays as the fallback for a device whose dialer cannot be resolved, and `ACTION_DIAL` plus the telecom in-call service are now declared in `<queries>` so the app is allowed to see them on Android 11+.

### Added

- **The phone says so when a parent changes something.** Extra time, a pause, and a resume now arrive as a notification the child can read and dismiss: *"30 minutes more on YouTube today"*, *"Limits are paused until 3:15 PM. Emergency calls still work."*, *"Limits apply again, starting now."* They live on their own `pd_parent_updates` channel (`IMPORTANCE_DEFAULT`), so a family can silence these messages without silencing the guard's *"nothing is being blocked"* notice. Posting is best-effort: with notifications denied the command still applies and is acknowledged, a deadline that has already passed posts nothing instead of naming a pause that is not there, and a deadline past midnight says *"tomorrow at 3:15 PM"* rather than a clock time that would name the wrong day.
- **A limit warns the child five minutes before it closes an app.** Until now an app simply vanished at its limit, and the first explanation was the block screen — which reads like a crash and teaches a child to look for a workaround instead of understanding the rule. Five minutes before the budget runs out the phone posts one quiet notice: *"5 minutes left on YouTube"*, *"It closes when the time runs out. A parent can add more."* It is silent, and it never repeats — one per app per day, spent against the same usage day the ledger counts into, so moving the phone's clock cannot earn a second warning. It is posted on both enforcement paths, so a Device Owner handset gets it as well, and a pause or a deleted limit retires the notice rather than leaving a countdown that is no longer true.
### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **The block screen says when a pause ends, and now takes one value instead of nine arguments.** A pause is time-boxed, but the screen could only say *"for now"* because the guard never passed the deadline it already knew. The screen now names the hour on the phone's own clock — *"A parent has paused this app until 3:15 PM"*, *"It comes back on its own at 3:15 PM"* — formatted locally (`DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)`), so a 24-hour locale reads `23:15` and a phone in another timezone names its own hour rather than the server's. The screen's facts and its sentences were also split into an immutable `BlockUiState`, which is what lets the composable take three parameters instead of nine and the copy be read by a test instead of only by a child.
- **The usage line names the apps a child actually uses.** Over a hundred bundle ids now resolve to the name a parent would recognise — YouTube Kids, Samsung Internet, Signal, Spotify, Minecraft, the Phone app, the home screen — so "Most used today" reads as what it was rather than as `com.google.android.apps.youtube.kids`. An app with no entry loses its reverse-DNS address instead of gaining punctuation: `com.acme.photo_editor` shows as *Photo editor*, and a trailing `app`/`mobile`/`client` segment is stepped over rather than spoken. Each id was checked against the app's store listing instead of guessed, because a wrong friendly name is worse than a plain one. A new `portal/test/format-timezone-ux.test.mjs` pins the reading end to end: the durations a parent scans and a screen reader speaks agree at the boundaries (under a minute, the 60th and 61st minute, the day rollover), a deadline that has already arrived says so instead of counting down from zero, one instant is the right calendar day on both sides of midnight in `America/Los_Angeles` and `UTC`, both daylight-saving switches land on the correct day, an unrecognised zone still renders, and the package labels stay names. Every clock and zone in it is injected, so it passes whatever timezone the machine running it happens to be in.
- **A phone that cannot see where it is now says which of the three reasons it is.** "Location is on" and "location is being recorded" were the same sentence on every screen. The app now reports the phone's Location switch and the difference between a permission it never had and one that covers only the time the app is open, and the portal answers each with the setting that actually fixes it: the phone's own switch, the app's permission page, or "Allow all the time". Until now a family could set a location policy, see nothing arrive, and find every screen insisting the permission was fine. The phone also stops asking providers for a fix when its own switch is off, instead of waiting out two twelve-second timeouts per sync for an answer the platform had already refused.
- **The accessibility answer is read from the same place the rest of the app reads it.** A phone whose accessibility master switch was off, but whose enabled-services list still contained Phone Diary, reported its guard as granted — so a limit could be published, shown as active, and enforce nothing. It now reports what the guard itself believes, and the phone's Collection access screen says the switch is off rather than "waiting for Android access".

### Added

- **The app asks for the background location grant it has always needed.** Declared, never silently granted: it is the only way the phone can read a position from the sync that runs with the app closed, and without it those samples were refused while the permission page said location was allowed. The portal names the one setting.

### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **`location_background` is a reported capability with no consent category.** It carries the foreground-only limitation so it can be explained without marking a working permission as not granted — `rpc_record_consent_v1` refuses to enable a category whose capability is not `granted`, and folding the limitation into `location` would have left those families unable to turn location collection on at all. `CapabilityReporter` sends it in a second call so a server that has not run the migration still receives every capability it already knows.

## [0.6.3] — 2026-12-06

### Added

- **The phone can check in on demand.** A **Check in now** button on the paired screen sends a full pass immediately instead of waiting for the automatic window, and then says what actually happened: *"Checked in just now"*, *"Could not check in just now. The phone keeps trying on its own"*, or *"The check-in was refused. This phone has to be paired again"*. Pressing it runs the same collection and upload path as every other sync, inline rather than through WorkManager — a scheduled "now" waits for a fifteen-minute window, and on an image whose job scheduler accepts work and never dispatches it, that window never arrives. The status sentence above the button refreshes from the pass's own record, so the header and the receipt cannot disagree.
- **A usage duration can now be read out as well as scanned.** `accessibleDuration(seconds)` returns both halves of the same figure: what the page shows (`1h 5m`) and the same amount in words (`1 hour 5 minutes`, singular where it should be, zero units dropped so it says *1 day* rather than *1 day 0 hours*). The visible half is the existing `duration()` output itself, so an `aria-label` or a screen-reader span cannot drift from the number beside it.

### Fixed

- **The block screen reads a time limit in the unit the policy stores it in.** A rule's daily budget is stored in seconds, and the screen was treating that number as minutes and multiplying by sixty — so a one-minute limit behaved like an hour and the screen dismissed itself while the phone still had the app suspended. Releasing the app also no longer runs on the main thread, so the screen cannot stall while the platform answers.
- **A code seconds from expiry no longer reads "in 1 seconds".** Countdown and "how long ago" copy now comes from one singular/plural helper — *in 1 second*, *in 1 minute*, *1 minute ago* — and the time left is floored rather than rounded, so a pairing or invite code is never described as lasting longer than it does. Both helpers take the current time as an argument instead of reading the clock inside the body, which is what makes those sentences testable: "does this say 1 minute or 2" should not depend on when the test happens to run.
- **The device page no longer claims a refresh that never happened.** The live status panel on a phone's page refreshes itself every fifteen seconds. When the sign-in had expired the server answered with a redirect to the sign-in page, the browser followed it without saying so, and the panel reported *"Updated just now"* over data that had not changed since the session ended. The refresh now asks for the fragment without following redirects, stops when it gets one, and says the session has ended — no further polling, no invented timestamp. Panels a parent had opened in the refreshed region also stay open instead of shutting under the cursor: the script records each open `<details>` (by id, explicit key, or the summary it is labelled with) and reopens the same ones in the replacement before the swap.
- **Two sync passes can no longer run at the same time.** Resuming the app, the periodic worker, the guarded block screen and an explicit check-in each started a pass directly. The queue is read with `EventStore.peek()` and advanced by the accepted count, so two overlapping passes uploaded the same events twice and the second trim removed events it had never sent — diary rows disappearing with no error on either side. Every pass now goes through `SyncGate`, which is what §16.6 of the sync protocol already required.

### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **Portal dates are assembled from named date parts in an explicit timezone.** Date and time formatting asks `Intl.DateTimeFormat#formatToParts()` for `year`/`month`/`day` in a named zone rather than slicing a formatted string or trusting the server's own clock, so "today" can be the phone's today instead of the server's. A zone the phone reported that no longer exists falls back to UTC — wrong by hours, but wrong the same way on every host, which is the difference between a bug that shows up in production and one a test can pin.

## [0.6.2] — 2026-12-06

### Added

- **A dropped push registration now repairs itself without the app being opened.** Every sync re-asserts the saved UnifiedPush registration, at most once per 15 minutes. If the distributor still holds it, nothing changes; if it dropped it silently — the case where no callback ever arrives — the distributor issues a new endpoint and the phone re-registers automatically.

### Fixed

- **Explicit push-registration refresh no longer deletes the endpoint it is replacing.** Because the server keys push endpoints by device, removing the old generation deleted the row the new generation was about to claim, leaving the phone with no endpoint at all. Refresh now rotates the connector instance and overwrites in place, and the rotation's own unregistration callback is ignored for a short window so it cannot remove live delivery.
- **Explicit push-registration refresh now rotates the UnifiedPush connector instance.** If Sunup has deleted an endpoint while the app's wrapped state still looks healthy, the Moto can create a fresh endpoint generation and clean up the old server registration without relying on the idempotent skip path.

## [0.6.0] — 2026-12-05

### Added

- **Curated managed updates now use the same trust boundary as self-updates.** The portal preserves the pinned repository, allowlisted package names, and allowed system-app targets; Device Owner update work resolves newer curated releases, verifies the package identity, trusted signer, version, size, and SHA-256, and submits them through the same full-install PackageInstaller path. Curated install results remain content-free local receipts.
- **Curated update retries are now package-scoped and bounded.** Each curated package/version has its own two-failure halt ledger, so one broken package cannot be retried forever or consume the self-update candidate budget.
- **Disposable Device Owner lifecycle evidence now has a real-device harness.** The opt-in Waydroid test applies the production policy, verifies managed controls, rejects a retargeted authorization, and confirms restoration before signed parent-authorized offboarding. Waydroid evidence remains separate from physical/OEM acceptance.

### Fixed

- **Managed policy application now fails closed on incomplete state capture or failed read-back.** Restrictions, affiliation, uninstall blocking, user-control packages, clock controls, permissions, system-app targets, hidden packages, Focus Lock Task, suspension restoration, and the ledger-owned baselines now return explicit results before an applied acknowledgement is possible.
- **Destructive reset commands now acknowledge only verified completion.** Local wipe, pairing-store clearing, and sync cancellation run before an `applied` receipt; failures stop the sequence and produce a bounded `reset_failed` rejection.
- **Push delivery no longer reports success when outcome persistence fails.** A wake whose job outcome cannot be recorded is returned as a retryable persistence failure instead of being counted as sent.
- **Portal family labels and passkey sessions are hardened.** Family names are escaped and IDs encoded before rendering, while passkey pages use the normal server-side session lifecycle and flattened session identity.
- **Managed policy editing preserves untouched updater and system-app fields.** Partial form submissions no longer discard the canonical repository, curated packages, or allowed system-app list; package-name validation now applies consistently in the JSON Schema and server validator.
- **Scheduled Focus Mode now records background Activity handoff failures and retries at the next boundary.** It does not claim Lock Task entry until the Activity lifecycle can perform it.

- **Configured managed-device fields no longer disappear in the portal editor.** The pinned updater repository, curated package list, and allowed system-app list now round-trip through the canonical `device_owner` policy contract.
- **Device Owner offboarding now restores captured managed state instead of clearing or replaying stale policy.** Private DNS, always-on VPN, FRP, Lock Task, restrictions, and package controls require read-back before ownership removal; stripped system apps are restored with per-package fault isolation.
- **Existing managed-state ledgers now migrate newly managed restrictions safely.** A newly introduced restriction captures its current baseline exactly once, joins the managed inventory, and is restored on offboarding without changing previously captured controls.
- **Focus unlock commands now reach an active Lock Task activity immediately.** A signed policy transition or schedule boundary can override a stale local focus decision, while unknown commands remain inert.

### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **Device Owner offboarding is now parent-authorized only.** The local removal PIN and obsolete Phase 1 acknowledgement gate are gone; the phone accepts only a signed, device-bound parent-portal command, and physical/OEM acceptance remains a separate release gate.
- **Native suspension remains explicitly platform-bound.** Android's public `DevicePolicyManager.setPackagesSuspended()` API does not expose the framework-internal `SuspendDialogInfo` overload; the source therefore does not claim a custom Phone Diary dialog for natively suspended apps. The child-facing status/receipt surfaces remain the transparency path, and OEM/API-level suspension UX is still a physical acceptance item.
- **Supabase CLI development tooling is pinned to `3.5.0`.** The upgraded CLI passes the complete local pgTAP and portal UX assertions.
- **CI now installs the locked Supabase CLI from the root lockfile.** GitHub Actions uses the same CLI version as local gates instead of floating to `latest`.
- **Collection consent now defaults every category to disabled.** Categories remain visible until the child explicitly enables each one; accepting the global disclosure no longer silently starts baseline collection.
- **Release publication no longer shares APK inodes.** The watcher uses atomic, hash-verified copies, and the release wrapper refuses dirty source revisions before packaging.


## [0.5.8] — 2026-12-04

### Added

- **Device Owner lifecycle controls are now symmetric and auditable.** The managed phone records bounded policy, package, network, FRP, Lock Task, and updater baselines; offboarding restores them in a fail-closed order and clears Device Owner only after read-back succeeds.
- **Tamper resistance and app governance are enforced natively when enabled.** The policy can lock debugging, Safe Mode, factory reset, unknown-source installation, uninstall/user control, hidden packages, native suspension, and configured system-app restoration while preserving launcher, dialer, IME, and emergency exemptions.
- **Focus Mode and schedule boundaries work offline.** Signed local bedtime/focus windows schedule Doze-safe reconciliation, native Lock Task allowlists, and transparent child-facing status without depending on a live network connection.
- **Network and reset protections are policy-driven.** Private DNS, always-on VPN lockdown, tethering restrictions, FRP accounts, affiliation, and bounded Device Owner status evidence are validated server-side and shown in the child and parent surfaces.
- **Managed updates expose bounded status.** Signed F-Droid metadata and APK identity checks, anti-rollback, serialized installation/offboarding, and halted retry state are recorded without persisting provider responses or APK contents.

### Fixed

- **Policy contracts now normalize both accepted Device Owner locations.** Server validation and the Android parser agree on root-level `device_owner` and nested `rules.device_owner`, including installed-package checks and configured system-app handling.

## [0.5.7] — 2026-12-04

### Added

- **F-Droid self-updates now require one trusted signing identity.** The index must declare a valid signer digest, and the downloaded APK must match both that index signer and the app's pinned release certificate before installation.
- **Managed update retries are bounded.** A candidate that fails two PackageInstaller commits is halted until a different version is advertised, while update submission and Device Owner teardown are serialized.

### Fixed

- **Managed policy application now fails closed.** Device Owner hardening runs before a policy is stored or acknowledged as applied, and required collection categories are taken from the newly verified policy rather than stale state.
- **Accessibility enforcement reconciles at runtime.** The guard refreshes after unlock and observes the secure Accessibility-services setting for the lifetime of the service, with safe registration and teardown.

## [0.5.6] — 2026-12-03

### Added

- **UnifiedPush wake delivery is optional and content-free.** The Android app registers one device-only endpoint through the authenticated RPC boundary, accepts only the exact `{ "v": 1, "t": "sync" }` wake marker, and routes a valid wake into the existing authenticated WorkManager sync path; periodic and foreground synchronization remain the reliability floor. Re-pairing and distributor unregistration best-effort remove the old endpoint without making push availability a pairing prerequisite.
- **UnifiedPush endpoint transitions are race-safe.** Each distributor registration uses a unique connector instance and wrapped local endpoint record; stale endpoint/unregistration callbacks are ignored, re-pair cleanup is retried durably, and a newer endpoint is re-registered if an old-device deletion races with rotation.
- **UnifiedPush registration retries in the background.** Distributor selection and endpoint refresh use constrained, backoff-based WorkManager retries after temporary distributor/network failures; the app does not require a permanent foreground notification or service to keep polling reliable.
- **Parents can request a phone check-in from the portal.** The device page uses a CSRF-protected, authenticated, deduplicated sync-request RPC and clearly reports that the request is queued, not proof of delivery or application.
- **Visible device pages refresh their inert status data automatically.** While the page is visible, the portal re-reads device status, usage, recent commands, and installed-app data with same-origin cookies, no-store responses, bounded backoff, and no endpoint or token exposure; focused interactive content is left untouched.

### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **Collection consent is enable-only.** The Android app no longer renders a `Turn off` control or exposes a local/API withdrawal path. Once a category is explicitly enabled, loss of the underlying Android access is reported as a capability gap; the consent RPC rejects withdrawal attempts with `CONSENT_REVOCATION_NOT_ALLOWED`.

## [0.5.5] — 2026-12-03

### Fixed

- **Notification-listener access now reflects Android's granted setting.** On Android 16/OEM builds where the compatibility package query can omit an enabled listener, the phone now parses the system's user-granted listener setting directly, so capability reporting and the paired-screen guidance no longer show a false missing-access warning.

## [0.5.4] — 2026-12-03

### Fixed

- **Restored or re-paired phones can finish collection consent.** The paired screen now shows an explicit collection-disclosure acceptance card when the global child consent flag is absent; accepting it is visible and user-driven, after which category actions can synchronize instead of appearing inert.

## [0.5.3] — 2026-12-03

### Added

- **Device Owner provisioning now has reproducible QR assets.** The README and guard-hardening guide embed generated Android Enterprise SVGs for both system-app policies; the generator emits an explicit white background, omits the non-provisioning ADB QR, derives each Setup Wizard payload and release-certificate checksum from the selected APK, and preserves the exact JSON beside the images. `tools/build-release.sh` regenerates all variants from every signed release so they stay on the latest public version.
- **Parents can request a managed-phone app update from the portal.** The device page now queues a `check_update` wake command and explains that the phone verifies signed F-Droid metadata and the APK before Android installation; unmanaged and revoked devices do not receive the control.

### Fixed

- **Paired phones no longer crash while rendering their home screen.** The Device Owner status section now participates in the screen's single scroll container instead of nesting a second vertical scroller, removing the Compose infinity-constraint crash seen immediately after pairing.
- **Missing permission guidance stays truthful.** Paired phones now show separate Accessibility and app-notification cards only while those grants are missing; the cards refresh after Settings/runtime results and while the home screen is visible, so a revoked permission makes its card reappear.

- **Android update sessions now fail closed and clean up durably.** Ordinary PackageInstaller confirmations use per-session callback identities, abandon immediately when Android provides no usable action path, retain only behind a notification/foreground action, and schedule 24-hour cleanup for abandoned flows. Package replacement cleanup and accessibility re-arm run through retryable WorkManager work, and re-arm success requires secure-setting read-back.
- **Device Owner accessibility re-arm no longer crashes Android 36 phones.** Android can reject Device Policy writes to `enabled_accessibility_services` even for a Device Owner; the guard now treats that platform response as an incomplete re-arm and returns safely instead of crashing `MainActivity` on every resume.
- **A repaired phone no longer falls back to onboarding after a transient Keystore failure.** Legacy plaintext enrollment migration now preserves the paired record when wrapping is temporarily unavailable or throws, retries migration on the next read, and only replaces the JSON after a successful wrap; foreground watchdog, update scheduling, and package-replacement enqueue failures are logged and kept outside the UI crash path.
- **The local remediation gate is repeatable from a clean database.** After pgTAP resets development rows, the UX gate reseeds its local parent/device fixture; the Device Owner SQL test also isolates its single-active-signing-key fixture from ambient development data.
- **Session pages identify the browser holding the sign-in.** New sessions record a bounded user-agent string, existing current sessions use the request browser for display, and desktop/mobile Chrome/Chromium/Firefox/Safari, Edge, Opera, Samsung Internet, privacy browsers, WebViews, and common in-app browsers receive specific labels instead of the misleading empty-agent sentence.
- **Passkey registration now reaches the browser ceremony.** The portal CSP permits connections only to the configured Supabase origin, and the registration button shows a waiting state and renders cancellation/provider errors instead of appearing inert.
- **Concurrent Android session refreshes share one token rotation.** Overlapping API instances now perform one GoTrue refresh request, distribute the rotated session to every caller, and reuse a completed refresh after a 401 instead of invalidating the new token with a second rotation.
- **Gradle now allocates dated build codes.** Packaging uses the locked `YYYYMMDDNN` counter, resets to `01` each day, and accepts explicit CI/reproducibility overrides; the first December 1 release code is `2026120101` without a hand-edited version integer.
- **Portal collection status tells the three failures apart.** Parent pages now distinguish missing child consent, missing Android permission, and consented categories that have gone quiet, while RPC failures remain visibly unavailable instead of looking like an empty result.
- **Portal policy editing keeps internal collection contracts server-side.** Advanced collection checkboxes use opaque form tokens that round-trip to the exact Android/RPC category names without exposing identifiers such as `screen_text` or `location_precise` in checkbox values; navigation and session/error states also retain actionable recovery paths.
- **Portal restore-code forms now pass CSRF validation.** The “Generate a restore code” form includes the page's double-submit token, so the parent reaches `rpc_create_restore_code_v1` instead of being redirected with a session error.
- **Device-owner status now reaches the parent portal.** The phone's auditable `device_owner` metadata is retained by the bounded device-info RPC, so a managed handset is not shown as an ordinary install after its next check-in.
- **Managed-device links reflect the real state.** The phone status page now offers management details for a managed handset instead of inviting the parent to make an already-managed phone managed again.
- **Portal permission guidance is deduplicated.** When several policy categories depend on the same Android capability, the production device page names the affected categories once and explains the shared setting once.
- **Android consent now follows the visible permission state.** The child-facing screen pairs each policy category with its native runtime or special-access path, records consent only after a current capability report is granted, resynchronizes on return from Settings, and keeps precise location as a separate opt-in.
- **Supabase separates consent, capability, and delivery gaps.** The append-only consent RPC refuses enabled rows without a current platform grant, the device projection returns latest consent state, and collection-gap reports distinguish consent gaps, Android permission gaps, and silent delivery.
- **Supabase event ingress redacts sensitive payloads on every write path.** Notification title/text variants and `screen_text` are removed without the corresponding child consent, including when older clients omit or mislabel `consent_category`; metadata remains available for delivery diagnostics.
- **Device Owner offboarding is bound to the enrolled phone.** The portal obtains a one-use, expiring Ed25519 authorization from the signing function and queues the same command ID; SQL and Android both bind it to the device key fingerprint, policy revision, signing key, and target device before teardown.
- **Managed package targets fail closed without inventory evidence.** Policy validation rejects absent installed-app inventories and package targets the phone has not reported, while the release record documents the narrowly scoped F-Droid/direct-APK rationale for `QUERY_ALL_PACKAGES`.
- **Supabase rejects unknown consent categories.** The consent RPC now validates every category against the shared collection contract, preventing unsupported client strings from creating consent rows that policy and collection-gap projections cannot interpret.
- **Revoked phones stay readable without remaining controllable.** Portal management controls disappear, command issuance/fetching rejects revoked devices, queued work is cancelled, and UnifiedPush due-target selection excludes their endpoints.
- **Portal offboarding is exercised over HTTP.** The UX harness now checks the visible typed `UNENROLL` guard, refuses an incorrect confirmation without queuing work, and verifies a successful request carries a device-bound signed authorization.

## [0.5.2] — 2026-11-30

### Added

- **Signed F-Droid self-updates.** Owner devices check the public F-Droid v2 index, verify package identity, version, size, SHA-256, and release signing certificate, then use Android's user-consent installation path when silent installation is unavailable.
- **Branded Phone Diary assets.** Android launcher/status icons and portal favicon, PWA manifest, touch icons, and maskable icons now share the Phone Diary identity.
- **Small Android JSON stores now survive concurrent writers.** Event, capture-receipt, and applied-policy files serialize read-modify-write operations behind one process-local lock and replace JSON through a flushed sibling file, preventing torn documents and lost updates.

### Fixed

- **Pairing no longer labels an auth-provider failure as a bad policy.** GoTrue 422 responses now map to an authentication error while preserving their provider error code for diagnostics; PostgREST policy 422 responses keep their existing mapping, and pairing failures are logged under `PD_PAIR` without exposing them in the parent-facing sentence.

## [0.5.1] — 2026-11-30

### Added

- **The phone respects the device's appearance.** Onboarding, paired-phone, and block screens now default to the system light or dark color scheme, so the child-facing UI follows Android's appearance setting without a separate app toggle.
- **Android 12+ QR provisioning now has the required DPC callbacks.** The app declares and handles `GET_PROVISIONING_MODE` and `ADMIN_POLICY_COMPLIANCE`, selecting fully managed-device provisioning when available and returning successful policy compliance.

### Fixed

- **A same-app foreground session could outrun its budget.** The accessibility guard now re-checks the active package at most every 60 seconds, wakes sooner when only a few whole seconds remain, accrues monotonic time without discarding sub-second remainders, closes usage immediately when the screen turns off, and records the complete foreground interval when it ends. This keeps the exact budget boundary enforceable without flooding the diary with synthetic end events.
- **Supabase Preview migration-history drift.** Restored the exact production migration `20261125011750_claim_same_email.sql` that existed remotely but was missing from the repository, so local and hosted migration histories reconcile without changing production data.

## [0.5.0] — 2026-11-25

### In plain language

A limit a parent answers now reaches the child's phone while she is looking at the block
screen — measured at 56 seconds, with nobody touching the handset. A phone that has gone
quiet says so, naming the possibilities instead of letting a parent assume the diary is
simply empty.

On the child's side the numbers she sees are the numbers being enforced, her list says what
happened ("Opened Browser", not "Browser"), and if the app ever switches enforcement back on,
that appears in her list too. A parent who wants more than "hard to switch off" can make the
phone managed, at the cost of a factory reset — the portal states the price before the steps.

### Detail

- **A pause can no longer be stretched by moving the phone's clock.** `PauseStore` saves both the parent's wall deadline and an elapsed-time deadline measured against Android's monotonic clock, with the boot they were taken in. `TrustedClock` decides which one applies; while the phone stays on that boot, neither pushing the clock forward nor back changes the pause. Five new tests pin the decision before any preferences are involved.

The entries for everything in this release are recorded below, under 0.4.1: that section was
written in advance of its tag, and 0.5.0 is the first build to carry it. They are listed there
rather than copied here, so a change is described in exactly one place.

### Security

- **The portal's public health no longer names the build.** `/health` now answers only with `status`; deployment details moved to `/health/detail`, which requires a loopback peer with no Cloudflare header or a bearer token. The local gates read that endpoint and refuse to test a port serving another commit.
- **CSV exports neutralise spreadsheet formulas.** Values beginning with `=`, `+`, `-`, `@`, a tab or a carriage return are prefixed before quoting, in the portal and in the Android export.
- **Android 12+ no longer backs up the app's private data.** `dataExtractionRules` excludes every domain from cloud backup and cable device-to-device transfer, so the pairing identity and local diary cannot leave the child's phone through a system backup.
- **The trusted-clock core now backs the live guard.** Anchored elapsed time wins over wall time, clock jumps in either direction cannot move a pause or reset the usage day, and a reboot honestly reports the anchor as invalid. Pauses use monotonic deadlines, and grants preserve the minutes promised even when the daily limit was already exceeded.
- **UnifiedPush endpoints cannot point inside the network.** Registration refuses loopback, private, link-local and cloud-metadata addresses instead of accepting anything that starts with `https://`; delivery validates again and disables HTTP redirects so a public host cannot redirect a wake-up to a private one. The delivery test now uses an injected fetch at a public endpoint rather than a local server.
- **There is now a nightly encrypted backup and a restore drill.** `pg_dump --format=custom` is streamed into `age`, written atomically with mode 0600, and artifacts older than 30 days are pruned only after a new one succeeds. The drill decrypts the newest artifact, restores it into a throwaway Supabase Postgres container, and compares `families`/`devices`/`audit_log` counts with the live source; nothing touches production. Connection details, the recipient, and the identity stay in an operator-owned 0600 env file.
- **Audit history is now immutable and attributable.** SQL-level triggers reject both edits and deletions; authenticated chain verification is limited to family owners and parents; append operations record `x-request-id` (or `cf-ray`) and only a SHA-256 client-IP digest. Historical hash calculation is unchanged, so existing entries remain verifiable.
- **Edge Function CORS is allow-listed.** `sign-policy` and `notify-push` now share an exact origin policy for the production portal and local development ports, support an explicit `PORTAL_ALLOWED_ORIGINS` override, reject disallowed origins before authentication, and no longer emit wildcard `Access-Control-Allow-Origin`.

### Fixed

- **Android CI ktlint failure.** Formatted the `LimitsWatchdog.recordTransition`
  signature to satisfy the current KtLint function-signature rule.

## [0.4.1] — 2026-11-24

*Written in advance of the 0.4.1 build; the entries below are carried by 0.5.0.*


### Fixed

- **Sign-in on the deployed portal sent every parent to their own machine.** The systemd
  unit carried `PORTAL_PUBLIC_URL=http://127.0.0.1:8090`, and the portal builds the magic
  link's `redirect_to` from that setting, so an email from
  `https://portal.freyajeffers.rocks` pointed at `http://127.0.0.1:8090/auth/callback`: the
  parent's own laptop, where nothing is listening. It only showed up in production —
  local runs set the same value correctly. The deployed setting is now the real hostname,
  and `publicBaseUrl` refuses to let a loopback `PORTAL_PUBLIC_URL` capture a request that
  arrived through a tunnel, so a misconfiguration of this shape cannot silently lock out
  the public host again.

- **A child's "ask for 15 more minutes" was invisible on the page called Requests.** Her
  phone says "A parent will see it on the family page"; the portal's Requests page said
  *"Nothing waiting"* because it listed only commands, and the ask lived under "Pause and
  bonus time" on the device page. Asks now appear on Requests, with *Give 15 min* and *No*.
- **The child's limits card disagreed with the guard.** It showed the policy's allowance
  ("30 of 30 min left") while the guard blocked at 118 minutes, and "No time left today"
  while granted time was open. It now computes the effective budget (limit + granted
  minutes + the grant's floor) and reads usage from the same seeded source as the guard.
- **The diary said "Nothing recorded yet" underneath what it had just recorded**, and
  printed raw enums (`BOOT`, `SCREEN_OFF`) for most event types. The empty state now
  depends on the timeline being empty, and every timeline type has a sentence.
- **"no limits yet" appeared beside "Revision 1 · published a minute ago".** The label
  described the device's applied state, not what the parent had published; it now reads
  "not applied yet".
- **"not in the phone's app list" contradicted the usage table** on the page before, which
  lists those same packages. It reads "used, not listed" and explains package visibility.
- **"1 times a limit was reached" and "1 apps opened."** Singular forms are explicit now
  rather than a trailing "s" being chopped.
- **A granted request only arrived when the child reopened the app.** The block screen is a
  different activity, so the app's foreground sync never ran while she sat on it. It now
  syncs when the screen is resumed and re-checks every twenty seconds while it is visible.

  Verified end to end on the handset: blocked with a zero budget, the child asked for
  fifteen minutes, the parent approved, and — with nothing touching the phone — the
  command went from `queued` to `applied` in 56 seconds (issued 05:32:38, applied 05:33:34)
  and the block screen closed itself in that same second, leaving the browser in front.

- **A rate-limited sign-in email was reported as "Bad gateway".** The hosted project's
  built-in SMTP allows only a couple of messages an hour; the portal passed that failure
  through as a 502, so Cloudflare showed "Bad gateway" and a parent would conclude the
  site was down. It is now a 429 with a sentence that names the path needing no email:
  *"or use Continue with Google, which does not send email at all."* Magic links on the
  deployed host still require custom SMTP credentials; Google sign-in works today.
- **The local Android gate ran on the wrong JDK.** `tools/check-android.sh` used
  `${JAVA_HOME:-17}`, and the host profile exports 25, so `detekt` failed with a bare
  `25.0.5.1` that reads like a version mismatch rather than a JDK the build cannot use.
  The script now checks the version and selects 17, saying so. `tools/check-ci.sh` runs
  both CI jobs locally, since the Android job previously ran only in GitHub Actions.

### Added

- **One person, one account.** Signing in with Google using the address a magic link
  already uses now claims that account's family instead of landing on an empty portal:
  `rpc_claim_same_email_v1` moves memberships, `families.created_by` and `devices.user_id`
  across, matching addresses case-insensitively and refusing anything unconfirmed.
- **Email sign-in now learns from a 429 instead of needing a switch.** `PORTAL_EMAIL_SIGNIN`
  takes `on`, `off`, or `auto` (now the default): an `auto` portal attempts the send, and
  once the mailer answers `429 over_email_send_rate_limit` it stops offering the form —
  with the sentence explaining why and naming Google — until a success clears the verdict
  (six hours, in memory, so a restart errs towards showing the form again).
- **The portal says when it cannot send sign-in email.** `PORTAL_EMAIL_SIGNIN=off` removes
  the email form and explains why, naming Google as the route that needs no mail; the old
  route answers 503 with the same sentence so a stale tab is not left with a dead form.
  It now runs in `auto`: the form is shown, and a refusal is explained rather than hidden.
  Measured on the hosted project, `POST /auth/v1/otp` answers
  `429 over_email_send_rate_limit`, which the portal reports as a temporary refusal naming
  Google; a malformed address is a 400 with "check it for a typo", not a 502.
- **A Device Owner may put the guard back (opt-in, off by default).** With limits enforced by
  an accessibility service, any child can switch it off in two taps. A `DeviceAdminReceiver`
  and `DeviceOwnerGuard` now let a phone this app *owns* re-enable the service via
  `setSecureSetting` before the watchdog posts anything. A normal install requests no admin
  rights at all — verified on the handset: receiver registered, no active admins, no owner.
  Provisioning needs a factory reset and cannot be undone in the field, so it was documented
  in `docs/13-guard-hardening.md` rather than executed against the shared test device.
- **A path to the fully-managed phone.** The Device Owner re-arm shipped with nothing telling
  a parent it existed, what it costs, or what to type. `/f/…/devices/…/managed` is that page:
  the factory-reset warning first, then the exact `dpm set-device-owner` command, the
  prerequisites, and how to undo it. The "limits are not being enforced" warning now links to
  it, so the dead end has somewhere to go.
- **A page that tells a parent how to make a phone managed.** The Device Owner code existed
  with nothing pointing at it: provisioning needs a factory reset and one `adb` command, and a
  feature a parent cannot find is one nobody has. The page states the cost before the steps
  (a reset erases the phone), gives the exact command, says what managing buys and what it
  does not, and insists the child still sees that the phone is managed.
- **The portal says when a phone's name came from the child.** A child may rename her own
  handset (the default is a model string, useless with two of the same phone), but the portal
  could not tell her name from the parent's — "old phone" beside a device in daily use read
  as the parent's own label. `devices.nickname_set_by` records whether the phone or a parent
  last renamed it, and the family card and device header mark "named by the phone".
- **Reloading the pairing page no longer cancels the code.** The code was rendered in the
  POST response, so a browser reload repeated the POST and issued a different code —
  silently invalidating the one a parent had just read out to her child. The POST now
  redirects and hands the code over in a two-minute httpOnly cookie that the page reads
  once, so a reload shows no code rather than a new one.
- **Blocking that is switched off now says so on the phone, and on the overview.** The app
  posts an ongoing notice ("Time limits are paused — nothing is being blocked") whenever a
  policy has limits and the accessibility service is off, refreshed on resume and after every
  background sync, and clears itself when the service returns. The portal's overview carries
  the same alert with the settings path, so a parent does not have to open a device page to
  discover that nothing is being enforced. Deliberately visible to the child: a watchdog that
  re-armed enforcement silently would contradict what this app promises her.
- **A phone that has gone quiet is called out.** An app cannot report its own uninstall — the
  package is deleted while it would be running — so the portal says the honest thing instead:
  after six silent hours the card reads "quiet for Nh — it may be switched off, out of signal,
  or the app may have been removed".
- **`tools/dev-seed.sh` re-registers the signing key.** `db reset` empties `signing_keys`
  while the private half survives in `functions/.env.local`, so every later publish failed
  with a bare `VALIDATION_FAILED`. The seed derives the public half and re-registers it.
- **Account settings show which ways in you have — and that email is already one of them.**
  `/account` lists Google, email link and passkeys with what is connected. It deliberately
  offers no "add email" step: GoTrue matches on the address, so an account created by
  Google still accepts a magic link and lands on the same user. Verified on the local
  stack — one user id before and after, identities unchanged — after an "add email" form
  turned out to be a no-op for exactly the case it was written for.
- `docs/ux-review-0.4.0.md` — the same household tested from both sides, with the filter,
  tickets, and what was fixed and verified in this pass.

### Fixed

- **The child's screen contradicted itself.** "Nothing is being recorded" appeared three
  lines above today's saved activity counts and a limit described as applied. It now
  separates what stopped (sending) from what continues (the local diary) and from
  enforcement, which only the guard's own banner may claim. `"34 time limits"` reads
  `"34 times a limit was reached"`.

- **The family card said nothing about where the child is when no home was set.** The
  card answered "how long" and, for the most common first-run state, stayed silent on
  "is she home" — not an error, an omission, which is the harder kind to notice. It now
  says *"No home set"* and links to the control on the same page that fixes it. A home
  with no position asks for one ("No location reported yet") instead of guessing, and a
  coarsened fix still refuses to answer: approximate location cannot place a phone inside
  a circle measured in metres.

## [0.4.0] — 2026-11-23

Published to the repository on 2026-11-24: `fdroid.freyajeffers.rocks/repo` serves
`versionCode` 2026112305 in both `index-v1` and `index-v2`, signed with the same release
key as 0.2.1 and not debuggable. 0.3.0 (2026112304) was never published before 0.4.0
replaced it, so the repository went from 0.2.1 straight to 0.4.0 for anyone updating.

### In plain language

- **A limit now reaches the phone when you open the app**, instead of up to fifteen
  minutes later. "Publish, then pick up the phone" is the moment a parent is watching,
  and it was the moment nothing happened.
- **Your child can see their own limits** — "Instagram, 20 of 30 minutes left today" —
  read from the same rules the phone enforces. Before this, the only way to learn a rule
  was to hit it.
- **Signing out ends the session, not just the browser's copy of it.** A session taken
  from a shared laptop used to keep working for the rest of the day; `/account/sessions`
  lists them and one button ends all of them.
- **The phone's own page no longer says "Today"** over numbers from a phone set up
  minutes ago. It says since when, and why Android's counters include use from before
  the app was installed.
- **The home card says "Can't tell"** when the position is too coarse to know, instead
  of the most reassuring answer from the least reliable data.
- **A "yes" to more time now actually gives the child more time.** It used to add minutes
  to an allowance already spent, so the next launch was blocked again.

### Added

- **Sessions you can end.** Signing out used to delete only the browser's copy of the
  cookie, so a session taken from a shared laptop kept working for the rest of the day,
  and there was no way to end one from anywhere else. Sessions are rows now: a
  30-minute sliding idle window under a 12-hour ceiling, `/account/sessions` lists them,
  and one button ends all of them — because "sign out everywhere" has to mean something.
- **The app name on the family card opens that app's limit.** From the overview, the
  app a parent just saw on the phone reaches its own limit in one click instead of
  going through the device page first.
- **The child can see their limits.** The paired phone now shows a "Your limits" section
  — *"Instagram — 20 of 30 min left today"* — read from the same policy the guard
  enforces and the same usage counter it measures. Previously a budget first appeared as
  a wall: an app closed, and the child learned the rule by hitting it.
  A spent budget reads *"No time left today"*; a rule for an app that was uninstalled
  reads *"This limit no longer applies — the app was removed"* rather than showing a
  quota for something that is not there; a phone with no policy shows no section at all,
  because "no app has a limit" and "this phone has not been set up" are different
  sentences. Verified on the handset and covered by eight unit tests and two
  instrumented ones.

- **The device page said "Today" over numbers from a phone paired minutes ago.** The
  family card had learned to say "since set-up"; the page behind it had not, so a phone
  set up four minutes earlier read "Today: 14h 34m". It now names its basis and explains
  that Android's counters include use from before the app was installed.
- **The phone told the child that nothing was being recorded, while their app usage was
  on the parent's page.** Pairing reports usage totals immediately, so the sentence was
  false in the one place the product promises transparency. It now says what is actually
  being reported and what has not been chosen yet.
- **The home card claimed "At home" from a position too coarse to know.** A coarsened fix
  is a ~1 km grid; the card added its accuracy to the radius, so the slack swallowed the
  circle and every approximate position read "At home" — the most reassuring answer from
  the least reliable data. It now answers "Can't tell" for an approximate fix, or for an
  accuracy wider than the circle, and timestamps every answer.

- **A parent's yes gave the child nothing.** Approving "ask for 15 more minutes" added
  the minutes to a day already over its limit, so the next launch was blocked again —
  the one situation the button exists for could not work. A grant is now a promise of
  minutes from the moment it is given, not a top-up to a spent allowance. Found by
  pressing the button on the handset; it had only ever been tested by inserting a
  request row with SQL.
- **The block screen quoted the first block's numbers forever.** The activity is
  `singleInstance`, so a later block arrives through `onNewIntent` and only the ask
  button was reset — the figures were `onCreate` locals. The child read "you have used
  1 minute" while the guard was blocking at 44.
- **A refused sync left no trace in logcat**, so a phone that silently stopped
  uploading looked identical to one with nothing to say.
- **The UX gate could pass while testing a phone that would never sync, and never
  returned when its output was piped.** Both are harness defects that make a green
  result mean less than it appears to.
- **The harnesses only ran on the machine they were written on**, because account
  addresses and base URLs were inherited from the shell rather than set by the script.

### Fixed

- **"Today" meant UTC, not the phone's day.** At 16:02 Pacific the device page looked for
  tomorrow's date, found nothing, and said "No usage reported for today yet" beside a
  phone that had reported 2h 15m that morning. Dates are now taken in the phone's own
  timezone, and when it has not reported since its midnight the page shows the last day
  it did, with the day named.
- **An app the phone used but never listed had no row on the device page**, so the "Set a
  limit" link on the family card landed on a page with no such app. The policy page had
  this right; the device page passed the data everywhere except into the view.

### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **The capacity ceiling is ~27 devices, not ~168 — the old figure counted a table that
  never existed.** Re-measuring against the schema that ships moved it by a factor of six.
  Three omissions: `daily_summaries` (400 rows per device in the published model) has no
  migration; `event_embeddings` did not exist at the first measurement; and
  `device_events` gained `search_text`, a stored `tsvector` and two GIN indexes. At 100
  devices the database is 1,825 MB, and **semantic search is 85% of it** — 1,545 MB of
  768-dimension vectors plus their HNSW index. §19.4 now carries the measured table, and
  `tools/capacity/run.sh` regenerates the schema on every run so the numbers cannot drift
  from it again. 27 devices is 9–27 households: still "one family, free, forever", no
  longer a small user base.


- **The app list a parent limits apps from now unions two package queries.**
  `getInstalledPackages` and `queryIntentActivities(MAIN/LAUNCHER)` are filtered
  differently, so a package could be visible to one and not the other; both are asked
  now, and an instrumented test asserts that every launchable package the app can
  resolve is reported. On the Waydroid image both resolve the same 13 — which is every
  launchable app it has — so this is a guard, not a fix for a measured shortfall. The
  Phase A gate of ≥ 20 apps still needs a real handset.
- **The phone's sync pass is readable one step at a time.** `performSync` was a single
  216-line function that carried a suppression for two code-quality rules. It is now an
  orchestrator over named steps — report what the phone can read, upload the app list,
  fetch the child's policy, upload its own details, take a position sample, then upload
  and apply — with the failure classification kept apart. Nothing about *when* each
  happens changed, and the order is now written down where the code lives, because the
  device tests are what enforce it. Two suppressions were removed; the one that remains
  covers a deliberately broad catch and says why.

- **The release gate now exists.** `docs/08` §20.7 has always listed ktlint, lint,
  and detekt as required, and none of the three was configured — the command failed
  before it ran a single check. ktlint and detekt are wired in, the source is formatted,
  and the gate is one command. `lintDebug` earns its place immediately: it found two
  API-33 calls in an app that ships to Android 12, where they would have crashed.

- `tools/publish-policy.sh` now requires `usage` in `rules.collection.required` and
  prints what the policy collects. An empty list is refused (`exit 1`) unless
  `PD_ALLOW_NO_COLLECTION=1`, because the device generates only required categories —
  so a policy that requires none looks exactly like a collector that is broken, and the
  difference has cost a test run before.

### Fixed

- **A published limit took up to fifteen minutes to reach the phone, even with the app
  open.** `syncNow` was only called after pairing, so "publish, then pick up the phone,
  then open the app" waited for the background window; a harness polling for the new
  revision timed out at seven minutes while the phone sat on the previous one. Opening
  the app now requests a sync, which is the moment a parent is actually watching.
- **The block screen explains a limit that is larger than the one that was set.** A "more
  time" grant raises the effective budget and leaves a floor behind, so a phone with a
  sixty-second limit blocked at 59 minutes and said so — accurate, and a flat contradiction
  of the portal. It now reads "The limit for today was 59 minutes, including 58 minutes a
  parent added, and you have used 68 minutes."
- **The limit-enforcement test claimed a budget it had not tested.** `tools/check-limit.sh`
  published a 60-second budget, the guard enforced 3580 seconds because of a grant from an
  earlier run, and the script passed while printing "publishing 60s budget" — it would also
  have passed if the budget had been ignored entirely. It now reads the budget the guard
  reports and fails with an explanation, naming `ALLOW_GRANT_DOMINATED=1` for the case
  where a stale grant is the expected cause.

### Verified

- **Screen and unlock events do arrive, and the dependency is now stated.** A policy
  requiring `usage` and `screen` was published, the handset went to sleep, woke, and
  unlocked: `SCREEN_OFF`, `UNLOCK` and `SCREEN_ON` were queued from the guard service's
  runtime receiver, synced (*"accepted 3 of 3 events"*) and stored. They are delivered by
  the accessibility service — not by the manifest receiver, which Android blocks — so a
  diary-only policy records nothing while that service is off. The device page already
  says so (*"This phone cannot collect everything your policy asks for"*); three view
  tests now pin that wording, including that a phone which has never reported is not
  accused of anything.

## [0.3.0] — 2026-11-23

A feature release. `versionCode` 2026112304.

The reviews kept returning to the same test: does the product tell a parent something
true, and does it tell them what to do next? Entry, enrollment, and the numbers were
fixed across 0.2.x. What was still missing were the two questions the whole thing exists
to answer — *is she home?* — and the child's side of the promise, a phone that can show
its owner what it recorded.

### Added

- **"Is she home?"** Each phone's card now says whether it is at home, how far away it
  is when it is not, and when it was last seen. You set home once — from a place the
  phone actually reported, with its age shown — and choose how close counts. Home is
  never guessed from where the phone usually goes; see §21.1c.
- **The child can see what the phone records.** The paired screen now carries a receipt:
  today's counts in plain words, and a list of recent items with a time and an app name.
  It holds no content — not notification text, not captured screen words, not
  coordinates — because the diary already holds those and a second copy on the child's
  own phone would be the opposite of a transparency feature. Kept for 14 days or 300
  entries, written from the single funnel every capture path already uses.

### Fixed

- **Signing in now shows who you are signed in as.** The portal stored the session in
  the shape Supabase returns (`user.email` nested) but read it in its own flat shape, so
  a parent who had just signed in — Google or magic link — saw no address and no "Sign
  out" in the header until the hourly refresh rewrote the cookie. Both shapes are now
  normalised where the cookie is written and read, which also repairs cookies already
  issued. Found by using the Google flow, not by a failing test: every page worked.
- **A sleeping phone no longer reports where it was hours ago as where it is now.**
  Android replays its last position after a sleep, and the stale-fix rule was applied to
  the cached path only — so a 3.8-hour-old position could arrive stamped with the current
  time and read as the child's location. The rule now covers both paths, and a sample
  carries its own age: the page says "measured 3h 54m before it was read" rather than
  implying it just happened.
- **"No location yet" no longer reads as "location is off".** With location required and
  no position received, the device page said location is only collected when the policy
  requires it — the one reading that is both wrong and unfixable by waiting. It now says
  location is on and nothing has arrived yet, which is a different state from the parent
  never having enabled it.
- **The consent checkbox and the pairing field can be read aloud.** A screen reader saw
  an unnamed checkable view and an unnamed edit field, because each drew its label as a
  sibling text. On the screen whose entire purpose is informed consent, the control that
  had to be understood was the one that could not be described.
- **A session from another installation signs you out instead of breaking the page.**
  Cookies ignore ports, so a browser signed in to a local portal could send that session
  to the deployed one, where every query failed and the page blamed itself. The cookie is
  now scoped to the backend it belongs to.

## [0.2.1] — 2026-11-23

A patch release. `versionCode` 2026112303.

**Correction, 2026-11-23.** This section first said the 0.2.0 APK in the repository was
debug-signed and could never be updated in place. Neither part holds up:

| Artifact in the repository | Signer | Debuggable |
|---|---|---|
| `com.jeffers.phonediary_2026112201.apk` (0.1.0) | `4F:7B:DC:20:…` — the release key | no |
| `com.jeffers.phonediary_2026112303.apk` (0.2.1) | `4F:7B:DC:20:…` — the same key | no |

There is no 0.2.0 APK in the repository at all: `versionCode` 2026112302 was never served.
Both artifacts carry the certificate in `release.p12`, so **0.2.1 installs over 0.1.0 as a
normal update. Do not uninstall first** — an uninstall deletes the diary, which is the
whole point of the app. The warning was written about a build that never reached the
repository, and was not re-checked against what did; keeping it would have told parents to
destroy their data to fix a problem they did not have.

`tools/verify-published.sh` now checks the published APKs rather than the build output —
signer against the keystore, no `application-debuggable`, and filename agreeing with the
manifest — because the file on the server is the one users install.

0.2.0 was built at 04:08:13, seventeen seconds before the last app fix landed, and then
was not published — which is why the repository jumps from 0.1.0 to this build.

The release path now fails in two places rather than one. Gradle refuses to assemble a
release without a keystore, and `tools/build-release.sh` re-checks the finished APK —
signer matches the configured keystore, `application-debuggable` absent — and deletes it
if either check fails, before the F-Droid watcher can publish it.

### Fixed

- **The parent's page no longer calls consent "collected".** "Everything required is
  being collected" was computed from permission flags, so a phone that had agreed to
  screen capture and never sent an event looked fully collected with an empty timeline.
  Required-but-silent categories are now reported separately, with the difference
  spelled out: not permitted, or permitted and not arriving.
- **A newly paired phone no longer claims to be recording.** The setup screen said
  "Recording to …" as soon as one sync succeeded, but policies are per device, so a
  fresh phone has none and captures nothing. It now says it is set up and waiting for
  the parent to choose what to record, and switches to "Recording" once a policy lands.

### Fixed

- **The portal now says when limits are not being enforced.** Blocking needs the
  accessibility service, but the only sentence that mentioned it was attached to
  *collection* requirements — so a family that set app limits and no collection saw
  "policy active", published a one-minute budget, and watched the browser open normally
  while the phone had been reporting `accessibility=denied` the whole time. The device
  page now leads with "These limits are not being enforced" and says where to switch it
  on.

### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **Setting up a phone is one job again.** Restore codes, the export/import controls and
  the debug-versus-release explanation used to sit in the middle of the setup screen, so
  a parent holding her daughter's handset read about build signing keys before entering a
  code. They now live behind "Moving to a new phone? Restore or export a diary", which is
  a different job on a different day.

- **The theme controls say what they do.** They were four 12 px glyphs — ☀ ☾ ● A — whose
  meaning lived only in a `title` tooltip, which a touch screen never shows and a
  61-year-old does not hover to find. They now read Light, Dark, Black, Auto, with the
  glyph kept as decoration and the group still announced as "Colour theme".

### Fixed

- **The public portal was served by a development process.** The deployment unit carried
  a drop-in setting `PORT=8091`, so it listened where the Cloudflare tunnel does not
  route, while a hand-started dev instance held `8090` — the tunnel's target — against
  the *local* database. `portal.freyajeffers.rocks` was therefore showing local test data
  from an older commit, and nothing alerted because both answered `/health` 200. The unit
  now owns `8090` with the hosted environment, dev runs take `8091`, and the dev script
  refuses the deployment's port rather than taking (or killing) it.

- **A working phone now says whose family it reports to.** The sentences for problems all
  named the family ("… no longer registered with Jeffers Household"); the four sentences
  for a *healthy* phone said "Recording is running. Last synced 8 minutes ago." — true,
  and silent about the only thing the person holding the phone needs to know. This is the
  child's device, where "who is this reporting to" is the whole question.

### Security

- A release build can no longer be produced from a checkout without the signing key.
  The failure is at configuration time, which is the only point that cannot be missed.

- A phone that paired with a second family left the first family holding an active
  enrollment for it. Adoption on re-enrolment only looked inside the enrolling family, so
  the same installation either added a second row or failed outright; the old household
  kept a device in its list and a key the server would still accept. A phone now moves:
  one row, one household, and the history stays with the family that recorded it.

### Fixed

- The block screen said "the limit for today was 1 minutes, and you have used 1" — plural
  for one, and a number with no unit, on the screen a child quotes back to a parent.

### Documentation

- The persona re-run and the two defects it caught are recorded in
  `docs/ux-review-0.2.0.md`.

## [0.2.0] — 2026-11-23

The first published build since 0.1.0. `versionCode` 2026112302. `0.1.1` was
published and then withdrawn: it carried a **debuggable** APK under the release
package name, and its changelog described it as "no functional change" when in fact
it contained everything below.

### Added since 0.1.0

- **Search across the diary** — prefix matching, filters (`in:`, `type:`, `channel:`,
  `has:text`, negation, `today`/`yesterday`/`last week`), trigram fuzzy matching, and
  semantic/hybrid ranking from local embeddings.
- **Publishing tells you what happened.** Saving a policy now confirms the revision
  number and says the phone will pick it up on its next check-in; the policy page also
  shows whether the phone has confirmed that revision yet. Publishing an identical
  policy no longer creates a new revision.
- **Usage figures say what they measure.** "Today" now means the local day, and a phone
  set up less than a day ago reports "since this phone was set up" instead — with an
  explicit note when the reported time is longer than the phone has existed, which is
  what the platform's counters return on the first day.
- **A phone that cannot collect something says so.** Permissions are now reported on
  every sync, and the device page names the setting to change — "location — the location
  permission is switched off for this app" — instead of leaving a parent to guess whether
  the app is broken or the phone is refusing. The capability table existed and had never
  been used.
- **The child's own copy of the diary.** "Save my copy of this diary" writes the same
  CSV a parent can download — same columns, same checksum line — to a file the child
  picks. The parent's copy existed; a diary kept on someone without giving them a copy
  is surveillance with a receipt.
- **The answer to "how long on TikTok" is on the family page.** Each phone's card now
  names the apps used most in the period it is already describing, with the collector
  and the platform's own packages left out — a line the parent had to open a second page
  to find.
- **Remove a phone from the family.** A replaced handset, or one whose app was
  reinstalled, leaves a row that used to be permanently in the list. Removing it stops
  the phone reporting, cancels anything queued for it, and keeps its history in the
  diary — behind a typed confirmation, because two phones can share a name.
- **Sessions a parent can actually end.** Every sign-in is now recorded on the server,
  with a 30-minute idle timeout, and "Where you are signed in" lists them with a **Sign
  out everywhere** button. Before this, signing out only deleted the cookie on that one
  browser — a copy taken earlier kept working for the rest of the twelve hours, and a
  phone left signed in could not be ended from anywhere else.
- **A first run that exists.** A parent can now start a family or join one from the
  portal, get a pairing code for the child's phone, and send an invite link to the other
  parent. Before this the portal told a new account to "create one from the app" — the
  app is on the child's phone — and offered no control at all; the backend RPCs had
  never been called by anything.
- **A phone that says it is set up.** Pairing used to succeed with no visible change:
  the app always showed the setup screen, so a parent typed the code, saw nothing, and
  typed it again — making a second entry in the family. The phone now switches to
  "This phone is set up. It reports to <family>", names itself after its model rather
  than "Android phone", and can be renamed from that screen.
- **Sign-in without a password** — magic link, Google, and passkeys. A development
  password exists only behind `PORTAL_DEV_PASSWORD_LOGIN=1`; without it the route
  does not exist at all.
- **Screen text** as a policy category, with a per-app block list, `isPassword`
  exclusion, and its own capture interval.
- **More events** — screen on/off, unlock, boot, and app sessions with duration, so
  the diary explains its own silences.
- **App inventory and activity** — installed apps with checkboxes in the policy
  editor, plus installs, updates, removals, and opens.
- **Location** with a policy-controlled interval and provider list, coarsened on the
  device unless exact coordinates are consented to.
- **Statistics, verifiable export** (JSON and CSV with SHA-256 manifests), demo mode,
  and themes in the portal.
- **Backup and restore** — a parent issues a one-time code; the new phone spends it
  and receives the device's backup key.
- **Policy-owned capture intervals** for every collector, and pause scope as a policy
  setting rather than a hard-coded list.
- **Blocked apps**: capture is refused at ingest and retention keeps what was already
  recorded, instead of deleting history a parent asked to stop recording.

### Release tooling

- **CI exists.** Two jobs on every push and pull request: the database and portal gates
  (pgTAP, portal units, the first-run walkthrough) against a stack started inside the
  runner, and the Android gates (ktlint, detekt, lint, unit tests, a debug build) with the
  SDK platform fetched from Google's index. Neither needs a secret. The portal e2e, home
  check and the on-device limit check stay local on purpose — they need the policy signing
  key or a handset with an accessibility service — and `docs/09-delivery-and-quality.md`
  now lists exactly what runs and what does not.
- `tools/switch-build-type.sh` moves a device between debug and release without
  losing the diary; on a signing-key mismatch it refuses and changes nothing.
- `tools/check-limit.sh` proves a limit actually stops an app on the phone: the
  guard's block screen is on top, it says something a child can act on, and the block
  reaches the diary on the next sync. It now drives whatever serial `D` or
  `ANDROID_SERIAL` names, finds the device row **by that phone's model**, and refuses to
  run when the row belongs to a different handset — publishing a budget to one phone and
  measuring another used to be a silent PASS. Its first version slept eight seconds and read the
  database absolutely, so it reported a working limit as broken.
- The F-Droid watcher was fixed twice: it logged every ordinary file event as an
  error (burying real failures), it published debug builds that nobody could then
  update, and it watched `node_modules`/`.git` for 1.5 GB of memory. It is now
  vendored at `deploy/fdroid-watcher.py`.

### Known limitations

- **Location is verified end to end on the device except for the platform read.**
  The Waydroid image has no GPS and, although it accepts a mock fix (its `dumpsys
  location` shows one), it delivers no position to the requesting app: `getLastKnownLocation`
  returns null and location updates never arrive. The rest of the chain is now proven —
  the collector runs against the policy, the sample travels the real payload into the
  real queue and sync, is stored, and the portal renders it labelled "marked as a mock
  location by the device, so it may not be real". A sample from a real fix on a phone
  with GPS remains the one unverified link.
- **Screen, unlock, and boot events arrive** (verified on the test device: SCREEN_ON,
  SCREEN_OFF and UNLOCK reached the database). The receiver must be the one the guard
  registers at runtime; a manifest receiver is refused these broadcasts.
- **WorkManager is a request, not a promise.** On the Waydroid image the sync job is
  scheduled and never dispatched, and `force-stop` silently disables the accessibility
  service, which is what registers the screen receiver. Both look like "the diary is
  broken" and are only visible in the phone's own capability report.
- **`tools/publish-policy.sh` refuses a policy that collects nothing.** A body without
  `rules.collection.required` means the phone generates no categories at all, which is
  indistinguishable from a broken collector — so the script now requires `usage` by
  default, names what it will collect, and exits 1 on an empty list unless
  `PD_ALLOW_NO_COLLECTION=1`. Location is still opt-in: pass `PD_BODY_FILE` with
  `"required": ["usage","location"]`.
- Key Attestation is a prototype against a synthetic chain.
- Capacity: **~27 devices** on the free tier's 500 MB, measured against the shipping schema
  (§19.4). The previously published ~168 counted a table that never existed and predated
  semantic search, which is 85% of the database.
- **Google sign-in is verified end to end, with two test users.** The flow was walked
  in a browser against the hosted project: chooser → consent → callback → a session the
  portal can render. The third address, `bonifacefreya@gmail.com`, cannot be added — the
  console rejects it as "not associated with a Google Account or not eligible" — so
  Testing mode has two users, and any live testing must use one of them.

## [0.1.1] — 2026-11-23 *(withdrawn)*

Withdrawn from the repository: the artefact it published was **debuggable**, which
should never be served, and the entry below understates its contents. Superseded by
0.2.0.

Republished through the F-Droid pipeline after repairing the repository watcher.
**No functional change** — the app code is identical to 0.1.0; only `versionCode`
(`2026112301`) and `versionName` moved, so the published artefact could be verified.

The watcher had been "active" since 17 November while publishing nothing: it started
`inotifywait` with its stderr captured in a pipe nothing read, so the child blocked on
a full pipe and never delivered another event. It now merges stderr into stdout,
polls alongside inotify as a guarantee rather than a fallback, logs a heartbeat each
cycle, and is restarted by systemd (`Restart=always`). Verified by building and
watching `com.jeffers.phonediary_2026112301.apk` link, index, and serve publicly.

## [0.1.0] — 2026-11-22

The first complete slice: a child's phone reports what happened, a parent sees it and
sets limits, and the phone enforces them — with the child able to ask for more time,
and a visible block screen rather than a silent one.

### In plain language

- **Pairing.** You install the app, get a code from the portal, type it in. The phone
  and the portal now trust each other, and the phone holds its own key.
- **Limits.** Tick which apps matter and how many minutes a day each may have. The
  phone enforces it, including across reboots, and shows a block screen when time is
  up rather than pretending the app crashed.
- **Asking.** The child can request more time from the block screen; the parent
  approves or refuses in the portal. A parent can also pause an app outright for a
  set period.
- **The diary.** Notifications, app opens, installs and removals, screen on/off,
  unlocks, restarts, and — if you turn it on — screen text and location. Searchable:
  type `homework yesterday` or `in:chat tracking number`.
- **Policies are signed.** The server hands the phone a policy with a signature; the
  phone refuses anything it cannot verify, so a compromised backend cannot quietly
  change a child's limits.
- **Not a spy app.** Notification text and screen text each need the child's consent,
  enforced on the server (text is stripped before storage if consent is absent), and
  paused apps say so on screen.

### Added

**Migrating a device between builds**

- Encrypted export/import so a phone keeps its identity and diary across the
  uninstall that switching debug ↔ release forces. The key lives in Supabase
  (`backup_keys`), the file's SHA-256 is registered when written (`backups`), and a
  restore is refused unless the server recognises that exact file as this device's
  own — so a doctored copy or another phone's backup cannot be restored.
- Export clears the phone once the file is written (required, confirmed in the UI).
  Restore is offered only during onboarding, needs a parent-issued single-use code
  (15 minutes, stored as a hash), and clears local state first by default.
- `reset_device` command: a parent can wipe a phone and return it to setup, confirmed
  by typing `RESET`; the phone clears state, drops the pairing and stops syncing.

**Android client**

- Device pairing with per-device keys; the policy is verified with Ed25519 on the
  device (`security/PolicyVerifier`), so the server cannot forge limits.
- Enforcement through an Accessibility service with a visible block screen; usage is
  seeded from the platform's own counters so a limit set at noon still counts the
  morning.
- Pause, resume, bonus time, time requests, and an immediate `policy_refresh`
  command; a pause is time-boxed by the command's own expiry so a lost resume cannot
  leave a phone paused forever.
- Notification capture: identity, channel, category, actions, and a content hash for
  de-duplication; text only with consent.
- App inventory (package, label, version, system flag) plus install, update, and
  removal events; app-open events throttled by a policy interval (10 s default).
- Screen text with `isPassword` exclusion, per-app blocks, and a policy interval.
- Screen on/off, unlock, boot, and `APP_FOREGROUND_ENDED` with duration, so the diary
  explains its own silences.
- Location samples, coarsened on the device unless exact coordinates are consented
  to; sampling interval and usable providers come from the policy.
- Device identity metadata (model, OS, SDK, locale, timezone, screen, ABI, app
  version) and a Keystore-wrapped device key (StrongBox when available, TEE else).

**Backend (Supabase)**

- 32 migrations; RLS on every table; clients hold no write grants and never write a
  table directly — everything goes through RPCs.
- Append-only event chain with per-row hashes, plus offload-at-expiry so a diary is
  not silently truncated.
- Policy publishing: canonical bytes come from Postgres, the signature from an Edge
  Function, and a published revision is immutable.
- Ingest with consent enforcement, location coarsening, retention, and a validated
  event vocabulary that every write path inherits.
- UnifiedPush delivery with RFC 8291 encrypted payloads (no FCM, so de-Googled
  devices work), plus `pg_cron` jobs for push flush and retention.
- Search: full-text with prefix matching, filters (`in:`, `type:`, `channel:`,
  `has:text`, negation, date words), trigram fuzzy matching, and semantic/hybrid
  ranking using local embeddings (pgvector).
- App inventory, per-app digest, activity timeline, device statistics, and a rhythm
  summary (unlocks, screen-on, boots, longest sessions).
- Capture intervals and pause scope are policy settings with server-side clamps.
- Per-app capture blocks: ingestion refuses the content and retention keeps what was
  already recorded rather than deleting it.

**Parent portal (self-hosted, Hono)**

- Sign-in with **magic link, Google, or a passkey — no password**; a development
  password exists only behind `PORTAL_DEV_PASSWORD_LOGIN=1`.
- Dashboard, device page (identity, last location, limits, pause and bonus time),
  searchable diary, policy editor with the phone's own app list as checkboxes,
  statistics, export with SHA-256 manifests (JSON and CSV), demo mode, and themes.

### Fixed (found by re-running the UX review)

- **The limits editor published nothing.** The app rows were rendered beside the publish
  form instead of inside it, so their checkboxes belonged to no form: ticking an app and
  pressing "Publish these limits" submitted an empty limit set, and the portal answered
  "Nothing changed" however many times a parent tried. Limits set through the tick list
  had never been exercised because every automated publish used the JSON editor path.

### Fixed

- **No impossible totals and no "24h 60m".** Device counters that overlap could sum to
  more than a day — the family page showed "1d 0h" for a phone set up 39 minutes earlier —
  and the duration formatter rounded minutes apart from hours. The total is now capped at
  the time the period contained, saying so when it had to, and durations read as time.

### Verified

- **Location, on a real phone, with the coarsening the privacy promise depends on.** The
  policy names `location`, the phone samples the freshest fix it has, and the server
  stores `39.53, -119.81 · coarse · is_mocked: true` — the real fix 39.5296, −119.8138
  rounded to two decimals, with the mock flag kept so a parent is not told a test
  position is a child's. The portal shows it as "approximate (~1 km)" behind a
  mock-location warning. Precise coordinates remain unreachable, which is the safe
  direction: no consent screen on the phone can grant them yet (see `docs/10-decisions.md`
  §21.1b row 40).

### Added

- **The diary records when a limit stops an app.** The child saw "Time's up for Browser"
  and the parent saw nothing at all — no event, so a family page could not tell a working
  limit from a phone that had stopped syncing. A block now writes `LIMIT_REACHED` with the
  app's name, the budget and the usage, and appears in the activity timeline.

### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **Limits have their own page.** Apps, minutes, and publish are one screen; capture
  intervals, collection requirements, location sources, and the raw policy document moved
  to **Advanced settings**. Neither page can blank the other's half — that is asserted
  against real revisions, in both directions.
- **The phone page leads with what happened.** Today's usage and the limits come first;
  hardware details, moving to a new phone, and "start over" sit behind labelled panels,
  with the destructive one last and marked.

- Push moved from FCM to UnifiedPush, because the target devices have no Google
  services.
- The policy editor's raw JSON textarea became a per-app budget editor fed by the
  phone's inventory — no parent knows that Instagram is `com.instagram.android`.
- Pause scope moved from a hard-coded "managed apps only" into the policy
  (`rules.pause.scope`), with emergency calling and the launcher never pausable.
- Every capture interval (screen text, app opens, usage reseed, sync, location) moved
  from a constant into `rules.capture`.

### Fixed

- **A phone that had been set up stopped reporting without saying so.** Sync ran only
  from a WorkManager job, and on this test image the job is scheduled and never
  dispatched: the app looked healthy, the portal showed nothing for a day. Opening the
  app now syncs (throttled to 20 s), which is also the moment a parent expects the
  diary to be current.
- **A re-paired phone never sent its app list.** The "already sent" fingerprint lived in
  shared prefs and survived re-pairing, so the parent's list stayed empty against a new
  device row while the phone believed it had already uploaded.
- **App inventory was silent when it collected nothing.** One log line per sync now says
  how many apps were collected, whether the upload was skipped and why.
- Limits were measured from when the guard first saw an app, so a child could spend
  the morning's allowance afterwards; it now seeds from the platform's counters.
- Re-pairing a new phone inherited the previous device's policy, bonus time, and
  ledger, so it enforced a stranger's limits.
- Pairing the same installation twice created two devices: each attempt signs in a new
  anonymous account, so the server's "already bound" check never matched. Pairing is now
  keyed on an install id and adopts the existing row.
- Pairing errors were shown as the server's word — `NOT_FOUND` — on the setup screen.
  Every failure now has a sentence with an action, and a test fails if a code leaks.
- A phone whose family was deleted kept a session that failed every call, with no way
  out but uninstalling (which erases an unexported diary). The paired screen now offers
  "Pair this phone again" and says what is forgotten.
- The "ask for more time" button stayed disabled after one use (`singleInstance`
  reused the activity).
- The ask confirmation said a parent would see it "on their phone"; parents read the
  family page.
- Blocking exempted `com.android.settings` (its `FallbackHome` declares a HOME filter)
  while leaving the real launcher blockable, so a pause stranded the user.
- Pause scope `all` silently degraded to `managed` because package visibility hid the
  launcher.
- Semantic search also required the query's literal words, so "school assignment"
  found nothing.
- Screen and unlock events never arrived: they are implicit broadcasts, refused to
  manifest receivers, then refused to non-exported ones.
- A pairing code typed the way the app's own example shows it — `ABCD-EFGH` — could
  never work. The server compared the hash of the code exactly as typed, so the dash the
  hint suggests made every correct code wrong. Separators and case are now cosmetic
  server-side, and the portal shows the code grouped in fours.
- A phone whose family had been deleted kept saying "This phone is set up … Recording
  starts on the next sync" while the server refused every packet. The refusal was
  dropped as success, so nothing could correct the screen. The phone now records what
  the server said and tells the truth: "Waiting for the first sync", "Last synced 10
  minutes ago", or "This phone is no longer registered with <family>. Nothing is being
  recorded", with a button to pair it again.
- A working phone said "Recording is running" without naming the family it reports to, so
  the child holding it could not tell who sees the diary. Every healthy sentence now
  names the family.
- A session minted by one installation produced an unexplained 500 on another: cookies
  ignore ports, so a local portal's session cookie was sent to the hosted one and every
  query failed `PGRST301`. The cookie is now scoped to the backend, and an unverifiable
  token signs the browser out with a sentence instead of an error page.
- **The app never said that limits were not being enforced.** App blocking runs in an
  accessibility service, which the parent has to switch on in Android's settings — and
  nothing in the app mentioned it. With the service off, a published budget did nothing
  at all while the phone still said "This phone is set up". The paired screen now says
  "Limits cannot stop apps yet", explains it in one sentence, and opens the setting; the
  card disappears by itself once the service is on.
- **A paired phone stopped recording about an hour after pairing.** Supabase access
  tokens last an hour; pairing stored a refresh token and nothing ever used it, so every
  sync call turned 401 and the worker classified it as "re-authentication required" — a
  state only re-pairing fixes. The phone still looked paired and the portal still showed a
  policy, so the diary simply stopped with nothing said. The client now refreshes on a
  401 and retries once, and writes the new token back so a process restart keeps working.
- The setup screen crashed on launch on any phone that had already synced a policy:
  `retention_days` is written as an integer and was read as a string. A fresh install
  worked, so the crash only hit the phone a parent was actually enrolling.

### Changed

- **Android CI keeps the Android toolchain on the verified AGP 9.5.2 / Gradle 9.9.2 / Kotlin 2.4.21 line.** AGP 9.5.3 plus Gradle 9.9.3 and Kotlin 2.5.0 caused navigation-resource task isolation failures in clean CI builds; CodeQL also failed while compiling the Kotlin libraries. **Technical:** `android/build.gradle.kts` and `android/gradle/wrapper/gradle-wrapper.properties` pin the compatible trio.
- **A code that expires in fifteen minutes no longer says it has expired.** The pairing
  and invite panels printed `relativeTime(expiry)`, which answers "how long ago" and
  returns "just now" for a future timestamp — so a parent read "It works once and expires
  just now" on a code that had just been issued. A future deadline now has its own
  phrasing ("in 15 minutes"), and `relativeTime` refuses to describe a future time as
  "just now" even if something passes it one.
- **Accessible to the person it is for.** Lighthouse now scores 100 for accessibility on
  every portal page (93 before): the four theme controls were 12×16 pixel targets with no
  spoken name, headings skipped from `h1` to `h3`, and no page had a visible focus ring.
  Touch targets are 44px, the glyphs are labelled, and forms no longer zoom on iOS.
- **One command for the UX gates.** `tools/check-ux.sh` runs pgTAP, the portal e2e and the
  first-run walk, and refuses to point them at a deployed instance by accident.
- **No styling depends on attributes the browser discards.** The content policy forbids
  inline `style=`, so eleven of them were silently doing nothing — including the header's
  theme links, which only looked right because the colour was inherited anyway. They are
  classes now, and the "publish" bar uses a five-percent class ladder instead of a
  computed inline width. Both the templates and four served pages are asserted in the
  portal tests.
- **The number a parent reacts to is now the control that answers it.** Each app in
  "Most used" on the family card links to its own row on the limits page, highlighted on
  arrival, so "TikTok 1h 12m" and "make it stop" are one click apart rather than two pages.
- **Apps the phone hides are still limitable.** Package visibility means a phone can
  report hours in `com.android.chrome` while never listing Chrome; the limits page now
  includes apps with recorded usage under "not in the phone's app list", because a limit
  that cannot be set is not a control.
- **A granted request is worth the minutes it promises.** Asking for fifteen more minutes
  and having a parent approve it used to leave the child blocked: the grant was added to
  the daily limit, and a child asks precisely when the day is already over. A grant now
  also records a floor measured from the moment the parent said yes, so "fifteen more
  minutes" means fifteen minutes *from now*.
- **The block screen quotes today, not the first block.** It is one reused activity, so a
  second block shows new figures instead of the ones from the first launch — a child who
  had used 44 minutes no longer reads "you have used 1 minute".
- **Starting a family twice is not a second family.** `rpc_create_family_v1` is now
  idempotent per caller (advisory lock, `created: false` on a repeat), so the new
  one-click form cannot produce two households.

### Documentation

- `docs/ux-review-0.2.0.md` — an adversarial UX test in character as a 61-year-old
  parent, with the pragmatism filter, six red findings, and five screenshots.
- `docs/12-ux-remediation.md` — the remediation plan: three root causes, eight phases,
  the decisions needed first, and the tests that fail if the behaviour returns.

### Security

- The local development stack publishes Postgres, Studio, pgMeta, and Mailpit on
  `0.0.0.0` with no auth on Studio; a systemd unit now keeps 54321–54329 on loopback,
  in both `iptables` backends and in `ip6tables`.
- The portal holds no service-role key: it acts as the signed-in user, and RLS decides.
- Consent is enforced server-side, not by the device's claim.
- Secrets live outside the repository (`~/.config/phone-diary/*.env`, mode 0600).
- Key Attestation is verified on the portal host rather than in SQL; the chain
  validation is prototyped against a synthetic chain, not a real device.

### Known limitations

- **Location has never been sampled end to end on the test device.** Waydroid exposes
  no GPS and refuses mock locations, so the collector's gating and coarsening are
  proven by unit tests, and the server's rules by pgTAP, but no real fix has made the
  round trip.
- Key Attestation is a prototype against a synthetic chain.
- Capacity (~168 devices on the free tier's 500 MB) is extrapolated from a 100-device
  load measurement.
- Google sign-in is in Testing mode with **two** test users, and that is not a pending
  task: the third intended address (`bonifacefreya@gmail.com`) is rejected by Google
  itself — "either not associated with a Google Account or the account is not eligible
  for designation as a test user" — so two is the correct number until a real Google
  account is provisioned for it. An unorganised Google Cloud project caps the app at 100
  users for its lifetime.
- Semantic search needs the local embedding model; without it the portal falls back to
  keywords and says so.

### Released

| | |
|---|---|
| versionCode | `2026112201` (§20.5: date + daily counter) |
| versionName | `0.1.0` |
| APK | `com.jeffers.phonediary_2026112201.apk`, 32,133,345 bytes, APK Signature Scheme v2 |
| Signer | SHA-256 `4F:7B:DC:20:…:8D:77:23` (self-hosted repo, not F-Droid's build) |
| Repo | <https://fdroid.freyajeffers.rocks/repo> (index-v2, licence GPL-3.0-or-later) |
| Build | `tools/build-release.sh`, which reads the key and the Supabase URL from `~/.config/phone-diary/release.env` |

Not verified: installing this APK over an existing debug build. Android refuses a
different signature, and removing the installed app would wipe the test device's
diary - so the update path is unproven until it runs on a phone that was never
debug-installed.

### Verifying a release

```bash
npx supabase test db                 # 28 files, 239 assertions
cd android && ./gradlew :app:assembleDebug :app:testDebugUnitTest
./portal/test/e2e.sh                 # needs the stack, portal, and sign-policy running
```

## 2026-12-07 CI follow-up
- Wait for notice entrance animations before browser contrast audits so axe measures settled rendered colours.
