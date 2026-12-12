# Device Owner verification record

**Date:** 2026-12-05
**Repository:** `/home/freya/Projects/phone-diary`
**Status:** source, local/hosted migrations, CI gates, and signed 0.6.0 artifact verified; disposable Waydroid Device Owner lifecycle passes; real-handset update and inventory checks pass; destructive lifecycle/OEM acceptance remains separate

The previously published `0.5.8` artifact remains unchanged publicly. The signed `0.6.0` artifact was installed in place on the real Device Owner handset without clearing data, and the owner state survived; public F-Droid publication is recorded separately below.

## Verified without device mutation

- Android quality gate: `./tools/check-android.sh`.
- Android unit tests include policy planning, baseline ledger restoration, signed updater verification, package-installer outcomes, remote unenrollment authorization, Device Owner status evidence, and configured system-app target filtering.
- Portal Node tests and Supabase pgTAP tests pass; the full local pgTAP suite covers 54 files and 478 tests.
- The four Device Owner remediation migrations plus the package-validation migration are applied and read back in the linked hosted project: `20261204070000`, `20261204080000`, `20261204081000`, `20261204082000`, and `20261204133539`.
- Device Owner writes are gated by `DeviceOwnerGuard.isOwner`; policy application and offboarding never bypass the Android owner check.
- Offboarding is fail-closed: it restores captured managed restrictions, package controls, time settings, Lock Task, Private DNS, VPN, and FRP baselines; it also restores baseline system apps plus currently stripped `FLAG_SYSTEM`/not-`FLAG_INSTALLED` system packages with read-back checks before removing Device Owner.
- Curated update packages are optional but not a separate trust path: the portal emits the pinned repository and allowlist, and Android accepts only packages with a compiled trusted signer, a newer versionCode, bounded size, matching SHA-256, and a verified APK identity.
- The public `DevicePolicyManager.setPackagesSuspended()` API has no public `SuspendDialogInfo` overload. Native suspension therefore cannot be documented as showing a custom Phone Diary reason dialog; the child status/receipt remains the available transparency surface, and actual OEM suspension UX is a physical gate.
- Offboarding network restoration is baseline-aware rather than a replay of stale policy: it restores the captured Private DNS, always-on VPN, FRP, and Lock Task state and blocks owner removal when read-back fails.
- Device Owner evidence includes bounded affiliation IDs, expected affiliation, restrictions, and updater check metadata in the parent-facing device identity.
- Ordinary-install paths do not call Device Owner-only APIs.

## Package-visibility rationale

`QUERY_ALL_PACKAGES` is the reviewed exception for the Device Owner lifecycle: the app must
compare managed package targets with the installed package set and restore package state that
Phone Diary changed before removing Device Owner. The inventory contains package metadata only
(package name, label, version, and system-app flag); it does not read another app's files,
database, passwords, screen content, audio, or video. Ordinary package selection also declares
narrow launcher/home queries, and every Device Owner mutation remains gated by
`DeviceOwnerGuard.isOwner`.

The release channel is the project's self-hosted F-Droid-compatible repository and direct APK,
not Google Play. This distribution-specific exception is therefore documented and independently
reviewed here rather than presented as a general-purpose permission for an ordinary install.

## Disposable Waydroid evidence (not physical/OEM acceptance)

The final disposable image was `waydroid/lineage_waydroid_arm64` on Android 13/API 33. The exact final application and instrumentation APKs were rebuilt from this checkout, installed without uninstalling or clearing data, provisioned as Device Owner, and exercised with:

```text
sudo waydroid shell -- am instrument -w -r \
  -e device_owner_e2e true \
  -e class com.jeffers.phonediary.DeviceOwnerOnDeviceTest \
  com.jeffers.phonediary.test/androidx.test.runner.AndroidJUnitRunner
```

The final run returned `OK (1 test)` in `/home/freya/.hermes/cache/scratch/phone-diary-waydroid-device-owner-final-20261205T0900Z.txt`.

The harness exercised and read back the supported Waydroid paths: managed restrictions, uninstall/user-control protection, automatic time/time-zone, Lock Task allowlisting, system-app/package restoration, policy reapplication, native package suspension, Private DNS manager application, an instrumentation-APK `VpnService` with always-on lockdown and allowlist, retargeted-command rejection, and valid signed parent-authorization offboarding. Offboarding restored state before owner removal. Independent postconditions showed `dpm list-owners: no owners`, Calculator `hidden=false suspended=false enabled=1`, and Private DNS `opportunistic` with no host.

Waydroid capability limits are explicit: requesting `no_config_private_dns` does not survive DPM read-back on this image, so the harness tests the Private DNS manager separately and does not claim that restriction as verified. Waydroid also reports FRP unsupported; a non-empty FRP policy returns `Failed("frp_unsupported")` and no FRP recovery/reset was attempted. These results do not prove OEM suspension UI, captive-portal behavior, VPN/tethering firmware enforcement, FRP recovery authentication, reboot behavior, or distributor acceptance.

Artifacts and source:

- Harness: `android/app/src/androidTest/java/com/jeffers/phonediary/DeviceOwnerOnDeviceTest.kt`
- VPN fixture: `android/app/src/androidTest/java/com/jeffers/phonediary/TestVpnService.kt`
- Final debug APK: `android/app/build/outputs/apk/debug/app-debug.apk`
- Final instrumentation APK: `android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk`
- APK build log: `/home/freya/.hermes/cache/scratch/phone-diary-device-owner-final-artifacts-build11.txt`
- Final Android gate log: `/home/freya/.hermes/cache/scratch/phone-diary-final-check-android-20261205c.txt`

## Physical gate

The exact real test handset used for the current acceptance slice is `192.168.1.48:35849` (`moto g stylus - 2025`). It already had Phone Diary provisioned as an affiliated Device Owner. The signed `0.6.0` APK was installed in place with `adb install --no-streaming -r`; the app remained `versionCode=2026120505`, `versionName=0.6.0`, and `dpm list-owners` still reported `com.jeffers.phonediary/.admin.PhoneDiaryAdmin,DeviceOwner,Affiliated`. The release-signed instrumentation APK was then run against the updated app; `AppInventoryVisibilityTest` returned `OK (2 tests)`, and launching `MainActivity` returned `Status: ok` with `TotalTime: 504` ms.

The full lifecycle harness is intentionally **not** run on this shared real handset: `DeviceOwnerOnDeviceTest` is explicitly disposable and ends by clearing Device Owner. It remains valid evidence only on the disposable Waydroid image. The real-handset evidence is therefore limited to the non-destructive checks below:

- [x] `dumpsys device_policy`/`dpm list-owners` proves `com.jeffers.phonediary` is Device Owner and affiliated.
- [x] A higher-version, release-signed `0.6.0` update preserved the existing installation and Device Owner state without uninstall, data clear, or owner removal.
- [x] Release instrumentation APK, re-signed with the release certificate, ran the non-destructive app-inventory tests: `OK (2 tests)`.
- [x] `MainActivity` launched successfully from the updated release APK.
- [ ] Managed policy applies and reads back restrictions, package governance, Lock Task, DNS, VPN, and FRP state on this OEM.
- [ ] Reapplying the same policy is idempotent on this OEM.
- [ ] Removing a policy restores only Phone Diary-owned state.
- [ ] A failed or unavailable restoration blocks owner removal.
- [ ] A real reboot/process restart reconciles policy state.
- [ ] Ordinary-install behavior retains Android's visible permission and install confirmation UI.
- [ ] Silent updater behavior is verified on this physical Device Owner device.
- [ ] Native suspension behavior is verified on this OEM/API level, including the platform's visible suspension explanation.
- [ ] Private DNS is verified on Wi-Fi and cellular, including captive-portal fallback and restoration.
- [ ] Always-on VPN lockdown, tunnel-drop behavior, tethering enforcement, and read-back are verified with the target VPN package.
- [ ] FRP recovery behavior is verified on this OEM/API level using authorized parent identities.
- [ ] Remote offboarding is exercised on the shared handset; the disposable Waydroid harness already covers the signed, device-bound command path.

The shared handset must not be factory-reset or provisioned merely to satisfy the remaining items. If ADB is offline or times out, record the blocker and leave the device unchanged.

## Release evidence

Verified release artifact and public read-back from commit `05fc427`:

- APK: `/home/freya/Projects/phone-diary/android/app/build/outputs/apk/release/app-release.apk`
- Published copy: `/home/freya/Projects/fdroid-repo-public/repo/com.jeffers.phonediary_2026120505.apk`
- Package: `com.jeffers.phonediary`
- Version: `0.6.0` / version code `2026120505`
- Size: `37572430` bytes
- SHA-256: `20ba78a25e3c1c5802549f925ee143c833ae3805fd959fca2d0b73d453c1818c`
- `tools/build-release.sh`: passed; release signer matched the owner-only keystore and the APK was not debuggable.
- Device Owner QR assets were regenerated from this exact APK and point to `com.jeffers.phonediary_2026120505.apk`.
- The signed APK was installed in place on `192.168.1.48:35849` without uninstalling or clearing data; package and owner state were read back successfully.
- Local F-Droid verification: `PUBLISHED APKS OK`, including the new APK’s signer and manifest identity.
- Public F-Droid index: `https://fdroid.freyajeffers.rocks/repo/index-v2.json` returned HTTP 200 and records version `0.6.0`, code `2026120505`, the same size/digest, and signer SHA-256 `4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723`.
- Public APK: `https://fdroid.freyajeffers.rocks/repo/com.jeffers.phonediary_2026120505.apk` returned HTTP 200; downloaded bytes matched the local APK SHA-256 and size, and `apksigner` read back the expected release certificate.

No release credential values are stored in this repository or this record.

No consent write, factory reset, Device Owner removal, or VPN lockdown was performed as part of this verification. The five forward-only schema migrations were applied to the linked hosted Supabase project and verified by remote migration history.

## The 10-second HIL bench (v7 W11-03)

The physical checks above are the ones a person ran once, by hand, on one handset. From v7
W11-03 they are a command:

```bash
tools/test-device-owner-hil.sh --capture "docs/release/hil/$(date -u +%Y%m%dT%H%M%SZ)-$(adb shell getprop ro.product.model | tr -d '\r')"
```

It makes one `adb shell` call, reads seven probes (identity, `device_policy`, connectivity,
packages, appops, listeners, jobscheduler), measures the read against a 10-second budget, and
prints fifteen verdicts plus the vendor's quirk matrix. Nothing is written to the phone. The
report, the raw capture and the parsed facts are kept together in the directory given to
`--capture`, which is what makes a release's physical evidence reproducible: anyone can
re-run `--from-capture` on the saved file and get the same table.

Exit codes: `0` every check passed (warnings allowed), `1` a check failed, `2` the bench could
not run, `3` nothing failed but something could not be read. **Exit 3 is not a pass.** It means
this build of the bench has not been taught that image's `dumpsys` output; the phone is
untested, not verified. `tools/hil/README.md` holds the check table and the rules.

### Status of this ledger's physical rows

The bench was built and gated on fixtures, not on a handset: no phone was attached (the shared
Moto was off the network and the Waydroid image's `system_server` did not come up). What is
verified today is the harness itself — 15 checks over eight capture fixtures across API 31-36
and four vendors, the catalogue gate, and one negative control per fixture proving each rule
can fail (`python3 tools/test_hil_bench.py`). The physical rows above stay unchecked until the
bench is run with a phone attached and its output is committed beside this file.

Which of the unchecked rows the bench now covers, when a phone is attached:

| Row above | Bench check |
| :--- | :--- |
| `dumpsys device_policy` proves Device Owner and affiliation | HIL-04, HIL-05 |
| Managed policy applies and reads back restrictions | HIL-06 (and the policy dump's read-back) |
| Removing a policy restores only Phone Diary-owned state | HIL-07 for the uninstall block; the restore itself is the on-device `DeviceOwnerOnDeviceTest` |
| Ordinary-install behavior retains Android's visible UI | HIL-04 (ordinary tier: no owner, no admin), HIL-10 |
| Native suspension behavior on this OEM/API | HIL-09 for the baseline packages; the suspension dialog itself is not readable over adb |
| Private DNS | HIL-08 (configuration, not captive-portal behaviour) |
| Silent updater | not covered — it needs a published update, so it stays a separate run |
| FRP recovery, VPN lockdown, reboot reconciliation, remote offboarding | not covered — each needs an action this bench refuses to take on a shared phone |
