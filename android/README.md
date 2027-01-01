# Phone Diary — Android client

The device side. It is the system of record for the child's history, and the
place where the transparency promises are either kept or broken.

Built against the backend in `../supabase` and specified in `../docs`.

## Build

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64   # AGP fails on the host's JDK 25
export ANDROID_HOME=/home/freya/Android/Sdk
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

`local.properties` must point at the SDK (`sdk.dir=...`); it is gitignored.

Toolchain: AGP 9.5.3, Kotlin 2.4.21, Gradle 9.9.4, JDK 17, compileSdk 37 with
`compileSdkMinor = 2` (android-37.2, required by Compose 1.13), targetSdk 36,
**minSdk 33** (raised from 31 by KB-S0-5A1: every control the audit trail asks for —
the v3 signature schemes the updater reads, the API 33 permission and notification
behaviour, the per-app language configuration — is a 33 platform feature, so a build
claiming 31 was advertising support nothing had been tested against). AGP 9's built-in
Kotlin and the new Android DSL are enabled;
the legacy Kotlin Android plugin and compatibility flags are intentionally absent.

`versionCode` is allocated by `versioning.gradle.kts` as `YYYYMMDDNN`: local packaging
uses a locked counter at `~/.config/phone-diary/build-counter.properties`, resetting to
`01` each day. `tools/build-release.sh` pins that counter (`--build-state-file` to
override), allocates the code once, and passes it to Gradle as `-PpdVersionCode`, so the
packaging build neither reads nor writes it; `tools/allocate-release-code.sh` refuses a
code that is not above the published maximum before the build runs. The default path is fixed — it does not follow `XDG_STATE_HOME`, because
an interactive shell and a service can export different values and two counters for one
day let a build allocate a code that was already published. CI should provide persistent
`PD_BUILD_STATE_FILE`, `PD_BUILD_NUMBER`, or `PD_VERSION_CODE` rather than a global run
number. Use `-PpdVersionCode=...` for a reproducible build or run
`../tools/test-version-code.sh` to verify allocation and date rollover. A release build
also refuses a versionCode that is not above the highest published one
(`tools/check-version-order.sh`, covered by `../tools/test-version-order.sh`).

Reproducibility is measured, not assumed: `python3 ../tools/reproducible_build.py`
builds the tracked tree twice in separate directories and compares the two **unsigned**
APKs (the signed ones differ by design — APK Signature Scheme v2 uses RSASSA-PSS, whose
salt is random). The `reproducible` CI job runs it on every push; §20.3 explains what the
result means and how a third party verifies a published APK.

## Modules

Six Gradle modules, and the arrows point one way:

| Module | Holds | May depend on |
|---|---|---|
| `:core-security` | key material, the Ed25519 policy verifier, the trusted clock | — |
| `:core-ui` | palette, the five appearance modes, the type/spacing/motion scales, the component kit, and the copy and icons it draws | — |
| `:core-data` | the encrypted local store (Room + SQLCipher), the enrollment record, the API client, the sync envelope | `:core-security` |
| `:feature-guard` | the accessibility service, the limits watchdog, the pause and bonus ledgers, the block screen | `:core-data`, `:core-security`, `:core-ui` |
| `:feature-admin` | the writes that exist only once the phone is a Device Owner | `:core-data`, `:core-security`, `:feature-guard` |
| `:app` | screens, sync, push, backup, the self-updater, and the composition root | all of the above |

The three calls that would otherwise point upward — suspending a package as Device Owner,
asking the sync engine for a pass from the block screen, and the owner-only update schedule
the boot receiver needs — are interfaces the lower module declares and
`PhoneDiaryApplication.onCreate` installs once, before any service or activity exists.
`ModuleGraphTest` holds the graph: it fails on a dependency the build file does not
declare, on a module that imports a package owned above it, and on a `settings.gradle.kts`
that has drifted from the list.

`ktlintCheck`, `detekt` and `lintDebug` are unqualified in `../tools/check-android.sh` and
in CI on purpose: an unqualified Gradle task name runs in every module that declares it,
where `:app:ktlintCheck` would format one module and skip five.

## Dependency verification

`gradle/verification-metadata.xml` pins a SHA-256 for every dependency and plugin artifact
Gradle resolves, and `gradle/wrapper/gradle-wrapper.properties` pins the distribution zip.
Verification is on whenever the metadata file exists, so a dependency that is not in the
lock fails the build with *"Checksum missing"* rather than being downloaded and trusted.

That is the intended failure. To add or upgrade a dependency, record what was actually
resolved — never delete the metadata:

```bash
./gradlew --write-verification-metadata sha256 \
  ktlintCheck detekt lintDebug :app:testDebugUnitTest :app:assembleDebug
./gradlew --write-verification-metadata sha256 \
  :app:verifyRoborazziDebug :app:assembleDebugAndroidTest
```

The runs merge their findings into the file; each task group is needed because test,
Roborazzi and lint tool artifacts live in configurations a plain `assembleDebug` never
resolves. Commit the metadata with the dependency change, then run the ordinary gate with
no `--write` flag: that second run is the proof the lock is complete.

The same `check-android.sh` run ends with the compiled-manifest gate
(`../tools/verify-dpc-manifest.sh`), which reads the built APK rather than the source tree;
`../tools/test-verify-dpc-manifest.sh` proves each of its seven checks still rejects.

## The local store

The queue, the signed policy and the child's receipt live in one Room database,
`databases/diary.db`, encrypted with SQLCipher. The key is 32 random bytes generated on
first use, wrapped by `DeviceKeyVault` (StrongBox where the phone has it, the TEE
otherwise) and stored in `noBackupFilesDir/pd_db_key.bin` — a file the system's backup and
device transfer never read, because a key restored onto another phone is useless and one
restored over a freshly generated key would lock the new database out.

Two behaviours are deliberate and tested:

- **Fail closed.** A wrapped key that cannot be unwrapped, or a database that will not open
  with its key, throws `StorageUnavailableException` and reports
  `StorageState.CORRUPTED_OR_WIPED`. The app never mints a replacement key over ciphertext
  that would still be on disk — a wiped Keystore must look broken, not look empty.
- **One cutover.** On first open, `LegacyMigration` imports `events.json`, `policy.json` and
  `captures.json` in a single transaction, then overwrites each file with random bytes and
  zeros before deleting it. A file that cannot be parsed is left where it is rather than
  erased with its contents.

The facades the rest of the app calls (`EventStore`, `PolicyStore`, `CaptureLog`) kept their
signatures, so no feature changed shape. They are synchronous, as the JSON stores were, and
the database allows main-thread queries for that reason; the store is opened on a
background thread at startup so the first capture does not pay for the key unwrap and the
migration.

Schema version 1 is exported to `core-data/schemas/` by KSP; a version 2 needs it.

The app's own backup (`BackupService`) excludes the database key and the legacy JSON files.
Restoring a backup wipes the encrypted store and its key first, so a restore can never
produce a database without the key that opens it.

## What exists

| Area | State |
|---|---|
| Upload envelope (§16) | done — serializable `SyncEnvelope`, local cap checks, backlog chunking |
| Error contract | done — `PTxxx` → `ApiError` → `SyncAction` (retry / re-auth / drop / surface) |
| Pairing code entry | done — forgiving normalization, strict alphabet (no I, O, 0, 1) |
| Policy verification | done — Ed25519 over canonical bytes, plus hash agreement check |
| Onboarding screen | done — single consent disclosure, code entry, gated Pair button |
| API client | done — anonymous sign-in, enrollment, sync, policy fetch, `PTxxx` mapping |
| Device keys | done — Ed25519 keypair, PEM export, SHA-256 fingerprint |
| Pairing | done — the button really enrolls and reports the family it joined |
| Sync worker | done — WorkManager periodic (15 min) plus immediate on pairing |
| Policy application | done — verifies Ed25519 on-device, pins the key, acknowledges applied/rejected |
| Commands | done — fetched each sync; `bonus_time`, `pause`, `resume`, and `policy_refresh` are applied and acknowledged, anything else rejected as `unsupported` |
| Pause scope | done — `rules.pause.scope` of `managed` or `all`; emergency packages and the launcher are never paused |
| Time requests | done — the block screen asks, the parent answers, the grant raises today's limit |
| Usage collection | done — `UsageStatsManager`, gated on the `PACKAGE_USAGE_STATS` appop |
| Accessibility-service blocking | done — foreground detection, local ledger, block screen |
| Notification listener | done — app and time always; text only with consent, which the server enforces |
| Device identity | done — manufacturer, model, OS, SDK, locale, timezone, screen, ABI, app version |
| Location | done — one sample per sync; coarsened locally unless exact coordinates are consented to |
| Policy collection requirements | done — a policy declares required categories; the portal shows unmet ones as gaps |
| Local state | done — `diary.db` encrypted with SQLCipher under a Keystore-wrapped key; `device.json` in `noBackupFilesDir`, private key Keystore-wrapped (TEE, StrongBox where present) |

The Pair button performs a real enrollment: it creates this device's anonymous
Supabase user, generates an Ed25519 keypair locally, and calls
`rpc_enroll_device_v1` with the typed code. If the build has no backend
configured the button is disabled and says so, rather than failing at the tap.

Pairing also tries to attest the phone (§19.3): it asks the portal for a challenge, creates
a Keystore key with it, and sends the certificate chain back for a short-lived verdict. That
needs the portal's address at build time; without it the phone simply enrolls unattested and
the server records `unknown`, which is also what an emulator or a vendor without keymaster
attestation gets. Nothing about pairing fails because attestation did.

Device credentials are supplied at build time and never committed:

```bash
./gradlew :app:assembleDebug \
  -PpdSupabaseUrl=https://<ref>.supabase.co \
  -PpdAnonKey=<publishable key> \
  -PpdPortalUrl=https://portal.<your domain>     # optional; needed only for attestation
```

The default points at `http://10.0.2.2:54321` (the emulator's route to the local
stack). Cleartext HTTP is allowed **only** in the debug manifest, so a release
build keeps the platform default of refusing it.

## Verified on a device (Waydroid, API 33)

No emulator is available on this host (no KVM, aarch64), so the app is tested on
Waydroid. Real run, not a compile:

```
adb install --no-streaming -r app-debug.apk      → Success
adb shell cmd appops set com.jeffers.phonediary GET_USAGE_STATS allow
adb shell am broadcast -p com.jeffers.phonediary \
  -a com.jeffers.phonediary.DEBUG_PAIR --es code <code>

I PD_DEBUG: pair: ok device=434dc1d8-... family=d0d0d0d0-...
```

The database then held that device with `app_version 0.1.0`, `os_version 13`,
`last_seen_at` set by the heartbeat, and **4 usage buckets of real data** —
launcher 75,175 s, notiMind Lite 702 s, Phone Diary itself 117 s, permission
controller 16 s. WorkManager registered its job and the crash buffer stayed
empty.

`DEBUG_PAIR` / `DEBUG_SYNC` live in `src/debug` and call the same
`EnrollmentService` the onboarding screen uses, so the device run exercises the
production path. They are absent from release builds.

### Two bugs only the device found

1. **Android already owns the `BC` provider.** `Security.getProvider("BC")` is
   non-null on Android (a stripped BouncyCastle with no Ed25519), so an
   `addProvider` guard silently skipped ours and pairing died with
   `NoSuchAlgorithmException: no such algorithm: Ed25519 for provider BC`. The
   JVM has no such provider, so every unit test passed. Fixed by passing the
   provider *instance* (`security/Ed25519.kt`) instead of resolving it by name;
   `Ed25519ProviderTest` now recreates the Android condition by squatting the
   name.
2. **A freshly installed app is in the stopped state**, so broadcasts are
   withheld until it has been launched once. `am broadcast` returned
   `result=0` and did nothing; `am start` first made it work.

## Why BouncyCastle

`PolicyVerifier` verifies policy envelopes with Ed25519. The Android platform
only gained an Ed25519 provider in API 33, which is now this build's floor
(`minSdk 33`, raised from 31 by KB-S0-5A1), so the dependency is no longer about
compatibility — it is about determinism. A verifier that resolves whichever
provider the OEM image ships is a verifier whose behaviour differs per phone, and
this one decides whether a signed policy is applied at all. BouncyCastle is the
pinned implementation: an extra dependency for every device, and the same answer
on all of them.

## Tests

JVM unit tests, no emulator needed. Most of them are pure Kotlin; the visual matrix renders
real Compose through Robolectric (below):

- `SyncEnvelopeTest` — pins every wire key against the server's columns, cap
  enforcement, and chunking. The server's pgTAP suite pins its side of the same
  contract, so a rename on either side fails a build.
- `ApiErrorTest` — every `PT` code maps to a named error, and the retry decision
  is explicit per code (retrying a stale revision forever would spin).
- `PairingCodeTest` — case, spaces, dashes, ambiguous glyphs, wrong lengths.
- `PolicyVerifierTest` — genuine signature verifies; one changed byte fails; a
  different key fails; malformed key material returns false instead of throwing.
- `EncryptedStorageTest`, `LegacyMigrationTest`, `DatabaseKeyVaultTest` — the store's
  contracts over a real Room database: queue ordering and trimming, re-post replacement,
  the single policy row, receipt retention, the one-time JSON import (including an
  unreadable file left in place), and the fail-closed key decisions. They run on framework
  SQLite because SQLCipher's engine is a native Android binary; the encryption itself is
  `EncryptedDatabaseOnDeviceTest` on a phone, which opens a real SQLCipher database, checks
  the file does not start with the plaintext SQLite header, and proves a wrong key cannot
  open it.
- `LiveEnrollmentTest` — skipped unless `PD_SUPABASE_URL` and `PD_ANON_KEY` are
  set. When they are, it runs the whole flow against the real local backend: a
  parent issues a pairing code, an anonymous device enrolls with it, the same
  code is refused for a second device, an envelope uploads and is counted, a
  replayed event id is a no-op, and the client verifies a self-signed policy.
  The stock local HTTP endpoint requires the explicit
  `PD_ALLOW_LOOPBACK_HTTP=true` opt in; it only permits `127.0.0.1`, `localhost`
  and `::1`, and is never valid for production or another host. Use an HTTPS
  reverse proxy URL instead when testing TLS end to end. The test prints:
  `WARNING: PD_ALLOW_LOOPBACK_HTTP=true enables insecure cleartext HTTP to loopback for LiveEnrollmentTest only; never use this mode against production or a non-loopback host.`

```bash
PD_SUPABASE_URL=http://127.0.0.1:54321 \
PD_ANON_KEY=$(npx supabase status -o env | sed -n 's/^ANON_KEY="\(.*\)"$/\1/p') \
PD_ALLOW_LOOPBACK_HTTP=true ./gradlew :app:testDebugUnitTest --tests '*LiveEnrollmentTest'
```

It writes to the local development database: one anonymous user, one device,
one event, one usage bucket.

The verifier tests matter most: if verification passes when it should fail, the
signature buys nothing and the device is trusting the server to be honest.

### The visual matrix (Robolectric, no device)

`PhoneDiaryVisualMatrixTest` renders the five source-defined `PhoneDiaryThemeMode` entries at
three breakpoint-derived viewports (compact 320dp, medium 600dp and expanded 1024dp), at 100%
and 200% font scale. It covers the diary list, entry detail, editor, settings empty state and
four additional component/status surfaces: 270 screenshot comparisons in one run. The shared
Portal/Android dimensions are sourced from `../contracts/visual-matrix.json`; the
`SharedVisualMatrixContractTest` reads that same file from the test classpath and fails if theme
ids, Android modes, viewport representatives or font scales drift. Robolectric 4.18 ships the
native runtime for linux-aarch64 as well as x86_64, so it records and verifies on this host and
in CI; it renders at API 35 because the SDK 36+ sandbox jars need Java 21, which the rest of
this toolchain does not use.

```bash
# The one-command gate: render and verify all 270 matrix images.
./gradlew :app:verifyRoborazziDebug \
  --tests 'com.jeffers.phonediary.ui.PhoneDiaryVisualMatrixTest'

# After an approved visual change, update only this harness's baselines.
./gradlew :app:recordRoborazziDebug \
  --tests 'com.jeffers.phonediary.ui.PhoneDiaryVisualMatrixTest'
```

On a mismatch, Roborazzi writes the current image and comparison/diff image to
`app/build/outputs/roborazzi`, while the expected image remains at its golden path under
`app/src/test/screenshots/matrix`; the CI job uploads all three plus the HTML/JSON report.
A changed PNG is a review item, not a test to update until it passes. Motion is frozen during
the capture (`LocalReducedMotion`), so a frame never depends on when it was taken; the moving
states are held by `MotionTokensTest` and `CalmSkeletonTest`, which read the arithmetic.

### Instrumented tests (a real device)

Anything that needs a real Android runtime — permissions, services, the accessibility guard —
runs on the handset:

```bash
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
adb -s <device> install --no-streaming -r app/build/outputs/apk/debug/app-debug.apk
adb -s <device> install --no-streaming -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s <device> shell am instrument -w -r \
  -e class com.jeffers.phonediary.OnboardingRendersTest \
  com.jeffers.phonediary.test/androidx.test.runner.AndroidJUnitRunner
```

- `OnboardingRendersTest` — deletes the enrollment file, writes `retention_days` as an
  Int and again as a String, launches `MainActivity`, and requires the setup screen and
  its consent control to appear. This is the regression test for the launch crash: the
  preference was written as an Int and read with `getString`, so the app died on the
  first screen a parent sees. A parser unit test cannot catch that — the crash was in the
  screen's read.

Use `adb install --no-streaming`: streamed installs of the ~41 MB APK hang on this
device.
