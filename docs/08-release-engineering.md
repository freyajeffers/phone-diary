# Release engineering: F-Droid, signing, gates

> Part of the Phone Diary specification. Index: [README](../README.md) · §20

## 20. F-Droid release engineering

Distribution is our own signed repository plus direct APK. Both already have working infrastructure on this host; the plan reuses it rather than inventing a channel.

### 20.1 Channels

| Channel | Mechanism | Update path |
|---|---|---|
| F-Droid client | `https://fdroid.freyajeffers.rocks/repo` (existing repo, index signed by `keystore.p12`) | client auto-updates |
| Mirrors | replicas of the same signed bytes, any of which the client can be pointed at (§20.8) | client auto-updates |
| Direct APK | download from the portal or the repo URL | in-app check of the signed index, install via `PackageInstaller` with user confirmation |

Existing infrastructure to extend, not replace:

```text
/home/freya/Projects/fdroid-repo-public/
├── config.yml                 # sdk_path, keystore, repo settings
├── keystore.p12               # repo signing key  (mode 0600 — verify)
├── metadata/                  # per-app YAML: com.jeffers.<app>.yml
├── repo/                      # APKs + signed index-v2
├── staging/                   # the hand-off: verified APKs + provenance (R10-SC-02)
└── tmp/
fdroid-watcher.service         # publishes from staging/ into repo/ after verifying the signer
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
- verify what the pins resolve to: `android/gradle/verification-metadata.xml` records a
  SHA-256 for every dependency, plugin, POM and module file Gradle resolves, and
  `gradle-wrapper.properties` carries the distribution zip's own digest. A dependency
  Gradle has never seen fails the build instead of being trusted, so adding or upgrading
  one is a deliberate lockfile change in the same commit — see *Regenerating the
  dependency lock* below;
- no build timestamps or absolute paths embedded in resources or BuildConfig;
- release `versionName` must be a constant from the version catalog, not a git hash (the PantryCraft debug-only commit suffix must not leak into release builds);
- deterministic serialization: no `HashMap` iteration in generated resources;
- D8/R8 given identical inputs produce identical output — verify, do not assume;
- build twice in separate trees and compare; publish the digest next to the download.

**The gate.** `tools/reproducible_build.py` is the executable form of the last bullet,
and the `reproducible` job in CI runs it on every push and pull request:

```bash
python3 tools/reproducible_build.py            # build twice, compare, report
python3 tools/reproducible_build.py --keep     # keep both trees and the APKs
python3 tools/reproducible_build.py --compare a.apk b.apk   # compare two artifacts
```

It exports the *tracked* tree (uncommitted edits included, untracked files not — that is
what a clone would have) into two independent directories, generates a throwaway RSA
key per run, and builds `:app:assembleRelease` in each with the same synthetic
`versionCode`, `SOURCE_DATE_EPOCH`, `TZ=UTC`, no build cache and no configuration
cache. Two fresh trees are the point: `org.gradle.caching=true` means a second build in
the same directory could compare graded output with itself, and a release build writes
into `app/build`, which the staging hand-off no longer watches. The gate's trees live
outside `~/Projects`, and the throwaway-key APK is moved out of
`app/build/outputs/apk/release` as soon as it is built, so a gate run can never publish
anything.

**What "reproducible" means for a signed APK.** The two *signed* APKs are not
byte-identical, and that is expected: APK Signature Scheme v2 signs with RSASSA-PSS,
whose salt is random, so any two signatures over identical content differ. The gate
therefore removes the APK Signing Block (rewriting the EOCD's central-directory offset
so the result is still a valid, zipaligned APK) and compares the two **unsigned** APKs.
Byte equality there is the verdict. The signed digests are reported beside it, and the
difference between them and the unsigned digest is the signature, nothing else. When the
unsigned APKs differ, diffoscope is run on them (`--diffoscope require` in CI, which
resolves the tool before the builds and records its version with the verdict) and the
first differing entries are named.

**The diffoscope is pinned, and checked.** Installing it from the runner's package index
is what made it a different program from one week to the next: ubuntu-24.04 served
diffoscope 249, then 259, and the tool that explains a difference silently changed with
the image. `tools/install_diffoscope.py` downloads the exact packages named by
`DIFFOSCOPE_PACKAGES` in `tools/reproducible_build.py`, refuses any archive whose
SHA-256 differs, and installs only those; `--diffoscope require` then refuses any version
but `DIFFOSCOPE_VERSION`, so both the installer and the gate enforce the same pin. The
version that ran is printed by the job and recorded in `reproducible-build.json` as
`diffoscope_version`.

**What a release publishes.** Two digests, because they answer different questions:

| Digest | Question it answers |
|---|---|
| unsigned APK SHA-256 | *Can I rebuild this from source?* — what a third party compares against a build of the same tag |
| signed APK SHA-256 | *Is this the file I downloaded?* — integrity of the published artifact, which no rebuild will match |
| APK signer certificate SHA-256 | *Is this the app I already have?* — the pin in `tools/verify-dpc-manifest.sh` (DPC-07) and in `index-v2.json` |

Verification of the published artifact is then two steps: rebuild, take the unsigned APK
the gate produces, and compare it to the published unsigned digest; then copy the
published signature onto it and confirm the result is the published file, byte for byte:

```bash
apksigcopier copy published.apk rebuilt-unsigned.apk rebuilt-signed.apk
cmp rebuilt-signed.apk published.apk && echo "same artifact"
```

That is the claim the release notes carry, and the reproducibility job is what keeps it
true.

**Regenerating the dependency lock.** Gradle enforces the metadata whenever the file is
present, so a new dependency fails the first build with *"Checksum missing for ..."*. That
is the feature, not an accident: the fix is to resolve the artifact and record what was
actually downloaded, never to delete the file:

```bash
cd android
./gradlew --write-verification-metadata sha256 \
  ktlintCheck detekt lintDebug :app:testDebugUnitTest :app:assembleDebug
# and, because test, Roborazzi and release-only artifacts are resolved by their own tasks:
./gradlew --write-verification-metadata sha256 \
  :app:verifyRoborazziDebug :app:assembleDebugAndroidTest
PD_RELEASE_KEYSTORE=... ./gradlew --write-verification-metadata sha256 :app:assembleRelease
```

Each run merges what it saw into the file. Follow it with the ordinary gate — no `--write`
flag — which is what proves the lock is complete; a stale entry is harmless, a missing one
fails closed. The Android job in CI runs with verification on, so a lock that only works
on the machine that generated it fails there.

### 20.4 Signing and key custody

- One release key, recorded fingerprint, stored offline in two copies plus the repo key.
- APK Signature Scheme v2/v3; no v1-only builds.
- Losing the key means every user must uninstall — which destroys local enforcement history and forces re-enrollment. Key custody is therefore a release gate, not an ops detail.
- The repo key (`keystore.p12`) signs the index and is separate from the app key. Losing the repo key forces every user to remove and re-add the repository.

### 20.4a The key as it exists (recorded, not planned)

The release certificate is recorded once, in `tools/signing-allowlist.json`, and every
reader is held to that file by `tools/check-signing-allowlist.py`: the Android updater
(`SigningAllowlist.kt`), the portal's release-gate page, `tools/verify-dpc-manifest.sh`,
`tools/build-release.sh`, `tools/verify-published.sh` and the F-Droid watcher's pin
configuration. A digest written out in prose here would be a copy that can disagree.

| | |
|---|---|
| App signing key | RSA 4096, alias `phonediary`, validity 10,000 days |
| SHA-256 | in `tools/signing-allowlist.json` (`com.jeffers.phonediary`) |
| Location | `~/.config/phone-diary/release.p12`, mode 0600 |
| Password | `~/.config/phone-diary/release.env`, mode 0600 - never in the repository |
| Signature scheme | v2 + v3 (v1 disabled). v3 is the scheme that carries the signing-certificate rotation lineage and is what the phone's own updater reads to refuse a downgrade; every supported device (`minSdk 33`) verifies it, and v2 is kept beside it so an older verifier outside Android still reads the APK |
| Repo index key | `fdroid-repo-public/keystore.p12` - **separate**, as §20.4 requires |

Losing the app key means every user must uninstall: that destroys local enforcement
history and forces re-enrolment. Two offline copies are a release gate, not an
afterthought.

### 20.4b Verify what is published, not what was built

The artifact a parent installs is the file in the repository, so that is the file to
check. `tools/verify-published.sh` reads every `com.jeffers.phonediary*.apk` there and
fails if the signer is not the key in `release.p12`, if the manifest carries
`application-debuggable`, or if the filename disagrees with the manifest. It is a
read-only check and safe to run at any time.

Why this exists: the 0.2.1 notes warned that the published 0.2.0 APK was debug-signed and
required an uninstall. It was not, and no 0.2.0 APK was published at all — the repository
served 0.1.0 and 0.2.1, both carrying the release certificate and neither debuggable.
Acting on the note would have deleted a parent's diary. Build-time checks cannot catch
this class of error, because the mistake lives in what reached the repository rather than
in what Gradle produced.

The repository is shared with other apps, each signed by its own key; the script scopes
itself to one `PACKAGE` for that reason. Running it across everything reports a valid
signature from another app as a failure, which is how a gate gets ignored.

### 20.4c The compiled manifest is a release artifact too

Source review cannot see what the manifest merger produced. `tools/verify-dpc-manifest.sh`
reads the APK itself — `aapt2 dump badging`, `aapt2 dump xmltree`, `apksigner verify` — and
enforces the seven facts a Device Owner capable build must carry:

| Check | Fact |
|---|---|
| DPC-01 | applicationId is `com.jeffers.phonediary` |
| DPC-02 | `com.jeffers.phonediary.admin.PhoneDiaryAdmin` exists, is exported, is guarded by `BIND_DEVICE_ADMIN`, carries the `android.app.device_admin` metadata, and answers `DEVICE_ADMIN_ENABLED` |
| DPC-03 | `GetProvisioningModeActivity` is exported under `BIND_DEVICE_ADMIN` and answers `android.app.action.GET_PROVISIONING_MODE` |
| DPC-04 | `PolicyComplianceActivity` is exported under `BIND_DEVICE_ADMIN` and answers `android.app.action.ADMIN_POLICY_COMPLIANCE` |
| DPC-05 | no `android:testOnly="true"` — such an APK is refused with `INSTALL_FAILED_TEST_ONLY` |
| DPC-06 | minSdk 33, targetSdk 36 |
| DPC-07 | signed by the pinned certificate and not debuggable |
| DPC-08 | `HIDE_OVERLAY_WINDOWS` is declared, so `setHideOverlayWindows` is not a silent no-op |
| DPC-09 | the ordinary-install `UserSpaceAdmin` receiver exists, exported under `BIND_DEVICE_ADMIN` |
| DPC-10 | `MANAGE_EXTERNAL_STORAGE` is declared, so the all-files grant can be turned on |

`tools/check-android.sh` and the Android CI job run it against the debug APK with
`--allow-debug`, which skips only DPC-07 (CI has no release key); the other nine still run,
including the testOnly rejection, because a debug build is debuggable but must never be
test-only. `tools/build-release.sh` runs the same script with no flags on the signed
artifact, so a release cannot reach the repository unless all ten hold.
`tools/test-verify-dpc-manifest.sh` drives the gate through stub aapt2/apksigner tools and
proves all twenty-seven accept/reject cases, so a check that stops rejecting is caught by the
gate's own gate.

### 20.5 Versioning

`versionCode` = `YYYYMMDDNN` (date + daily counter), strictly increasing, never reused. `versionName` = semantic `major.minor.patch`. A rollback is a *higher* versionCode built from a previous tag, never a lower one.

The Android Gradle build now allocates that code instead of requiring a hand-edited integer. By default it uses the current date in `America/Los_Angeles` and stores the last daily counter in the owner-only state file `~/.config/phone-diary/build-counter.properties`; a filesystem lock and atomic replacement make concurrent Gradle invocations safe. Packaging tasks consume the next `NN`, including a failed build, and the counter resets to `01` when the date changes, so a code is never reused within a date. CI does not substitute a global run number: point `PD_BUILD_STATE_FILE` at persistent CI storage or provide `PD_BUILD_NUMBER`/`PD_VERSION_CODE` explicitly.

The default path is fixed and is deliberately not derived from `XDG_STATE_HOME`. Builds run from interactive shells and from services whose environments differ; if the path followed `XDG_STATE_HOME`, two processes could keep two counters for one date and the lower one could allocate a code that had already been published. `PD_BUILD_STATE_FILE` or `-PpdBuildStateFile` still selects an alternate file for CI or another host.

Before publishing, `tools/build-release.sh` refuses a build whose versionCode is not strictly above the highest published one for `com.jeffers.phonediary`, read from the APKs in the F-Droid repository (override with `FDROID_REPO_DIR`). Signing and debuggable checks cannot catch this: the artifact is well formed, it is just older than what is already installed. `PD_SKIP_VERSION_ORDER=1` bypasses the check for a build that publishes nowhere, and requires an explicit `-PpdVersionCode` so it cannot be used to skip the check on an ambient counter. `tools/test-version-order.sh` covers the comparisons and `tools/test-version-code.sh` covers the single path.

`tools/build-release.sh` owns the number for real releases. It pins the counter to `$HOME/.config/phone-diary/build-counter.properties` (or `--build-state-file PATH`), asks `tools/allocate-release-code.sh` for the next `NN`, and passes that exact value to Gradle as `-PpdVersionCode`. The allocator allocates once under the counter's lock and refuses the release before any APK is built when the code is not strictly above the highest published one, so a deleted, restored, or reset counter fails the release instead of producing a downgrade; the packaging build then neither reads nor writes the counter. An explicit `-PpdVersionCode` (the CI workflow derives it from the F-Droid index and GitHub releases) skips the counter and is checked against the published maximum unless the workflow's own `PD_SKIP_VERSION_ORDER=1` has already verified it. `PD_BUILD_STATE_FILE` in the environment is not consulted by the release script; `--build-state-file PATH` selects another counter. A build can still allocate from an alternate counter directly with `-PpdBuildStateFile`; that is an explicit choice for CI or another host, not an ambient default. `tools/test-release-code-allocation.sh` runs the real allocator twice from the same counter in environments with divergent `XDG_STATE_HOME` and asserts identical allocation, and asserts that a reset counter is refused.

For a reproducible or recovery build, set `-PpdVersionCode=2026120101` (full override), or set `-PpdBuildDate=20261201 -PpdBuildNumber=1`. `PD_BUILD_STATE_FILE`/`-PpdBuildStateFile` selects another counter file, `PD_BUILD_TIMEZONE` selects the date zone, and `tools/test-version-code.sh` verifies allocation and date rollover without using the default state file.

**Tag every release `v<versionName>`**, annotated, on the commit the published APK was
built from — the rule above has nothing to build a rollback from otherwise, and 0.1.0
through 0.2.1 shipped without one. The tag message records the versionCode, the signer
fingerprint, and the gates that passed, so the artefact and the claim travel together:

```bash
git tag -a v0.3.0 -m "0.3.0 — versionCode 2026112304 …"
git push origin v0.3.0
```

A release bumps **two** files, and they must agree: `versionName` in
`android/app/build.gradle.kts` and `version` in `portal/package.json` (which `/health`
reports, and which is how anyone asks a running portal what it is). They drifted for a
whole release — the deployed portal answered 0.2.1 while the product was 0.3.0 — so
`tools/check-ux.sh` now compares them and fails the gate when they disagree.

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
2. ktlint, lint, detekt, unit tests, migration tests — one command for the Android half:

   ```
   ./gradlew ktlintCheck detekt lintDebug \
             :app:testDebugUnitTest :app:assembleDebug
   ```

   The first three are unqualified on purpose: Gradle runs an unqualified task name in
   every module that declares it, so all six are covered. Then the compiled manifest:
   `tools/verify-dpc-manifest.sh --apk <release APK>` must pass DPC-01–DPC-07
   (`tools/check-android.sh` runs the debug half of the same script);

   ktlint needs `.editorconfig` (Compose names its screen functions PascalCase) and
   detekt needs `config/detekt/detekt.yml`, where every deviation from the defaults
   carries its reason. Both are enforced, not advisory: the release candidate is the
   build that passes them.
3. reproducibility: `python3 tools/reproducible_build.py` passes — two clean builds
   from the tracked tree, identical unsigned APK, and the digest recorded for the
   release notes (§20.3). The `reproducible` CI job runs the same command with
   `--diffoscope require`;
4. APK scan for GMS classes, analytics SDKs, and secrets, beside the dependency-level
   licence audit — `node tools/licensing/license-audit.mjs` classifies every declared
   Android coordinate and every locked portal package against
   `tools/licensing/policy.json`, refuses Google Play Services, Firebase and advertising
   SDKs by coordinate anywhere in `android/gradle/verification-metadata.xml`, and holds
   `NOTICE` (and the copy the app ships as `assets/NOTICE.txt`) to the attribution the
   distributed licences require. It runs on every push, before the APK exists, because a
   GPL-3.0 promise is broken by the dependency graph and not only by the classes;
5. versionCode monotonicity check against the published index;
6. the red team, before every major tag and after any change to a security surface:
   `python3 tools/test_redteam.py` then `python3 tools/redteam/redteam.py`. A `BYPASSED`
   verdict blocks the tag (P0 within 24 hours, P1 within 7 days, §25.7) and an `UNKNOWN`
   is recorded in the release notes rather than omitted — see
   [docs/15-threat-model.md](15-threat-model.md) §25.1 for why "could not run" is not a
   pass;
7. `fdroid update` succeeds and the index signature verifies;
8. the mirrors are synced and at least one verifies from outside the origin:
   `python3 deploy/fdroid-mirror.py sync` then `... check` (§20.8);
9. changelog entry and mapping file archived;
10. install the built APK on the API 31 and API 37 devices and complete one enrollment;
11. restart the portal unit and confirm `/health` reports the release commit, the
    hosted target, and a reachable backend.

### 20.7a A release is not deployed until the unit says so

The portal unit runs the source tree directly (`ExecStart=node src/index.js`), so
**restarting it is the deployment** — a `chore(release)` commit changes nothing a parent
can see until the process restarts. The 0.3.0 release had been tagged and pushed while
the unit still served `0040fefb03c0`, six commits earlier; every page looked fine and
`/health` was the only thing that knew.

After a release:

```bash
systemctl --user restart phone-diary-portal.service
curl -s localhost:8090/health | python3 -c 'import json,sys;h=json.load(sys.stdin);print(h["commit"],h["target"],h["supabase"])'
git rev-parse --short=12 HEAD
```

The two commits must match, `target` must name the hosted project (not `127.0.0.1`),
and `supabase` must be 200. Check `/sign-in` returns 200 through the unit as well: a
portal with a valid `/health` and a broken sign-in is exactly the failure the wrong
`SUPABASE_URL` produces.

### 20.8 Mirrors and failover

The repository is one signed identity. `entry.jar` is a JAR-signed file wrapping
`entry.json`; `entry.json` names the index and carries its SHA-256 and size;
`index-v2.json` names every APK with its own SHA-256 and signer certificate. An F-Droid
client walks that chain and refuses anything that does not verify, which is what makes a
mirror safe to be untrusted: a bucket, a Pages branch, or somebody else's disk only has
to serve the same bytes.

That means a mirror cannot be made more trustworthy by being ours, and it cannot be made
less trustworthy by being someone else's. What it can be is **stale**, which is the
failure this section exists for: a mirror that keeps serving yesterday's valid signed
index looks healthy and silently stops updating.

**Targets** are declared outside the repository, because they name buckets, hosts and
paths: `$PD_MIRROR_CONFIG`, or `~/.config/phone-diary/mirrors.toml` (mode 0600).
`deploy/mirrors.example.toml` documents the three kinds:

| Kind | Backend | Verification |
|---|---|---|
| `dir` | a directory — another disk, an rsync target, `file://` for the client | every file is read back and hashed |
| `rclone` | any rclone remote: Cloudflare R2, S3, B2, WebDAV | `rclone check --checksum --one-way` re-reads the remote and compares hashes |
| `git` | an orphan branch, e.g. GitHub Pages | the branch is cloned back after the push and every file is hashed |

**Publishing order is the atomicity story.** `python3 deploy/fdroid-mirror.py sync`
verifies the local repository first (the entry.jar signature, the index digest, and every
APK digest the index names — a mirror of an unverifiable repository is worse than no
mirror), then publishes in this order:

```text
APKs, icons and diffs  →  legacy index (index.jar, index-v1.*, index.xml/html/css/png)
                       →  index-v2.json  →  entry.json  →  entry.jar
```

`entry.jar` is the commit point: it is what a client reads first, so a client that reads
it mid-sync gets either the previous complete generation or the new one — never a signed
index whose files are still in flight. Every published file is then read back from the
target and compared, so a bucket that accepted a truncated object fails the sync instead
of being reported healthy. The record of what was published and verified is written to
`~/.local/state/phone-diary/mirrors.json`.

`deploy/fdroid-watcher.py` runs the sync after a successful `fdroid update`, so
publishing an APK updates every mirror; the journal then carries `MIRRORED` or
`MIRROR-FAILED <code> <stderr>`. A failed mirror never stops the watcher — the local
repository is still correct — but it is logged rather than swallowed.

**Failover is a property, not a promise.** `python3 deploy/fdroid-mirror.py check` walks
the mirrors in configuration order and verifies each the way a client would: fetch
`entry.jar`, verify its JAR signature, read `entry.json`, fetch the index it names and
compare SHA-256 and size, then hash the newest APKs and size-check the rest. It exits
zero when **at least one** mirror serves a verifiable copy:

```text
  ok    primary      https://fdroid.freyajeffers.rocks/repo   63 artifacts
  FAIL  r2           https://repo.freyajeffers.rocks          0 artifacts — HTTP 503
FAILOVER: PASS — 1/2 mirrors verify (preference order: primary, r2)
```

`--require-all` turns that into an alerting check (every mirror must be healthy), and
`--json` writes the per-mirror result for a monitor to read. The package under test is
`repo.package` in the config; its newest versions are downloaded and hashed in full, and
every other artifact is size-checked, so a check costs a release's worth of bytes rather
than the repository's.

**Cache headers on the mirror side.** APKs and icons are immutable and may be cached for
a year; `entry.jar`, `entry.json` and `index-v2.json` must be short-lived and revalidated
(`Cache-Control: max-age=60, must-revalidate`). The origin already sends `no-store` for
everything from `fdroid-repo.service`; a CDN in front of a mirror is configured, not
assumed.

**What a parent does if the primary is down.** Nothing, if the mirrors work: the F-Droid
client can be pointed at any mirror, and the direct-APK path in the portal uses the same
verification chain. The mirror list is therefore part of the release notes, not an ops
secret — a mirror whose URL nobody knows is not a mirror.

**Limits worth knowing before choosing a target.** The repository is about 3 GB, so a
GitHub Pages mirror is only viable for a pruned repository — Pages caps a site at 1 GB —
and the `git` kind exists for the day the repository is small enough or a separate
index-only mirror is worth having. Object storage (R2, S3, B2) and a second disk are the
targets that fit today. Credentials for an object store live in `rclone config` on the
host that runs the watcher; nothing in this repository holds one, and `check` needs only
the public base URL.

### 20.9 What not to do

- Do not publish a build whose versionCode was generated from a timestamp that can collide.
- Do not ship a `gms` flavor to the public repo "temporarily".
- Do not reuse the repo key as the app key.
- Do not rely on the F-Droid client being installed — direct-APK users must still get working updates.
- Do not compare signed APK bytes and call the difference a failure: APK Signature Scheme v2 is RSA-PSS, whose salt is random. Compare the unsigned APK; verify the signature with `apksigcopier`.
- Do not trust a mirror because it is ours, or distrust one because it is not — verify the chain, and treat "stale but valid" as the failure mode that matters.

## Migrating a phone between builds (§20.6)

Debug and release builds share `com.jeffers.phonediary` but not a signing key, so
Android refuses to install one over the other. The only supported path is uninstall →
install, and an uninstall erases the diary **and** the Keystore entry that wraps the
device's private key. The backup is what keeps the phone the same device afterwards.

**Export (on the current build).** Encrypts with the per-device key Supabase holds
(`backup_keys`), registers the file's SHA-256 (`backups`), then **clears the phone**:
preferences wiped through the API, databases and files removed, identity deleted,
sync cancelled. The clearing is required, not optional — a phone that keeps recording
after its diary was copied becomes a second, divergent device with the same identity.
The UI names the consequence and asks for confirmation before opening the file picker.

**Install the other build.** Uninstall is expected; the phone is already clear, so
nothing is lost by it.

**Restore (during onboarding only).** A fresh install shows the import controls; a
paired phone does not, because overwriting live state is how a device ends up half one
thing and half another. Restoring requires:

1. a **restore code** the parent issues from the portal (one use, 15 minutes, stored
   only as a hash);
2. the **file's hash**, which the device sends with the code so the server can refuse
   anything this device did not write;
3. the **key**, which the server releases only for that code and only after the
   provenance check.

The order is the safety property. Everything the file declares about itself — that it
is a Phone Diary backup, which format, which mode, how large — is checked **before** the
code is sent, so a foreign, truncated or passphrase-sealed file is refused without
spending anything. Only then is the code spent, and the digest sent with it is the
digest of the same read that is later decrypted: a document provider that swaps the file
between two reads cannot have a registered hash compared against different content.
Decryption, schema, package-name and device-identity checks all run before a single
preference is cleared, so a payload that fails them costs the code and nothing else, and
the failure says so rather than inviting a retry with a spent code. The code itself is
typed into a masked field on a password-type keyboard — no suggestions or autocorrect,
which would otherwise rewrite characters nobody can proof-read through the mask — and
cleared from the field once the restore succeeds.

Then local state is cleared (default) and the backup written. An option exists to
keep what is on the phone and merge, but it is off by default and labelled as not
recommended: two devices' state merged is a device that is neither.

Nothing about the restore persists on the phone — no PIN, no "remember this device".
A code that could be reused is a code a child could use to put an old diary back.

### Starting over instead

`reset_device` is a queued command a parent issues from the device page, confirmed by
typing `RESET`. The phone clears its state, drops its pairing and cancels sync, which
returns it to onboarding. It exists because the alternative — wiping from the device —
lets whoever holds the phone erase the diary.

## Moving a device between debug and release (§20.6)

Debug and release share an `applicationId` but not a signing key, so Android refuses
to replace one with the other (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`). The only way
across is an uninstall, which deletes the diary, the device key, and every unsynced
event. `tools/switch-build-type.sh` makes that explicit instead of surprising:

- It builds the requested type. For `debug` it sets `PD_SIGN_DEBUG_WITH_RELEASE=1`,
  so a debug build carries the release key and the two are interchangeable in place.
- It compares the APK's certificate with the installed one — both read as SHA-256 via
  `apksigner`, because `dumpsys` reports a short 8-character hash that can never be
  compared with it.
- If the keys differ it **refuses**, explains why, and changes nothing. Only
  `--allow-uninstall --allow-data-loss` proceeds, and then it takes a `run-as` backup
  first when the installed build is debuggable. On images where `run-as` is blocked
  (Waydroid, for one) it says a backup is impossible rather than pretending.

A device can only change keys by uninstalling, so choose the key before a phone has a
diary worth losing: install the release-key build first on any device that matters.

## The F-Droid watcher

`deploy/fdroid-watcher.py` (installed at `~/.local/bin/`, run by
`fdroid-watcher.service`) publishes APKs into the repo and re-indexes. It watches one
directory — the staging hand-off, `~/Projects/fdroid-repo-public/staging` by default,
`FDROID_STAGING_DIR` to move it — and never the ambient build output, because the gap
between "this APK exists" and "this APK was verified" is where a release pipeline
publishes an artifact nobody checked (R10-SC-02, R12-SC-06). `tools/build-release.sh`
stages an APK there only after the DPC manifest gate and the version-order check have
passed, beside a `.provenance.json` carrying the digest, package, versionCode, signer
and signature scheme it verified; `tools/verify-published.sh` compares what the
repository serves against that record and fails closed when they disagree.

Before anything is indexed, the watcher proves the artifact: `apksigner verify
--print-certs` must report exactly one signer, the APK must be v3-signed, and a package
named in `FDROID_PINNED_SIGNERS` (`package=sha256`, comma- or semicolon-separated) must
match its pin. `FDROID_REQUIRE_SIGNER_PIN=1` makes an unpinned package a refusal too, so
a host that owns its release key can turn the allowlist from advisory into mandatory.

With `PD_ENV=production` the watcher is a release gate rather than a convenience
watcher: it refuses to start or publish from a local developer tree (`/home/*/Projects`,
`/Users/*/Projects`) or a Gradle `build/outputs` directory, requires `FDROID_PINNED_SIGNERS`
so every package is pinned, and refuses an APK that lacks a matching
`release-evidence-vX.Y.Z.txt` beside it. The evidence file is a closed `key: value` record
declaring `schema: pd-release-evidence-v1`, the package, versionName, versionCode, APK and
signer SHA-256 hashes, the 40-hex commit, `source: clean-ci`, `reproducible: verified`, a
GitHub Actions `runUrl` and a UTC `builtAt`; every field must agree with what the watcher
derived from the APK. Production publishes clean-CI reproducible artifacts only.

Three failures it avoids:

- **Silence.** inotify can stop delivering without the process dying, and a watcher
  that logs nothing looks identical to a quiet week. It now runs a polling pass
  alongside inotify, with a heartbeat line each cycle, so "no output for five days"
  is visible rather than invisible.
- **Debug builds in the repo.** A debug APK has the release `applicationId` and a
  different signature, so anyone who installed it could never receive an update. The
  watcher skips `*/debug/*` explicitly, and an APK outside the staging directory is
  refused rather than read.
- **A same-version rebuild.** Publication is an atomic independent copy (never a
  hardlink: the staged file is the release pipeline's, and the repo's must not change
  under it) followed by `fdroid update --create-metadata --clean`, so a rebuilt APK
  with the same versionCode is re-scanned instead of quietly skipped.

Watching `/home/freya/Projects` wholesale also watched `node_modules` and `.git` lock
files; excluding them dropped resident memory from 1.5 GB to about 60 MB. The staging
directory removes the problem at the root: the watcher now has exactly one directory to
watch, and it is one the release pipeline owns.
