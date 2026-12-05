# Device Owner verification record

**Date:** 2026-12-04
**Repository:** `/home/freya/Projects/phone-diary`
**Status:** source, local/hosted migrations, CI gates, and public 0.5.8 artifact verified; disposable Waydroid Device Owner lifecycle passes; physical/OEM Device Owner gate remains blocked

The published `0.5.8` artifact is unchanged; the current offboarding/focus/evidence fixes are unreleased working-tree changes and require a later release before distribution.

## Verified without device mutation

- Android quality gate: `./tools/check-android.sh`.
- Android unit tests include policy planning, baseline ledger restoration, signed updater verification, package-installer outcomes, remote unenrollment authorization, Device Owner status evidence, and configured system-app target filtering.
- Portal Node tests and Supabase pgTAP tests pass; the full local pgTAP suite covers 54 files and 478 tests.
- The four Device Owner remediation migrations are applied and read back in the linked hosted project: `20261204070000`, `20261204080000`, `20261204081000`, and `20261204082000`.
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

The exact test serial is `127.0.0.1:3000`. The repository must not claim these checks until a disposable managed test device is reachable:

- [ ] `dumpsys device_policy` proves `com.jeffers.phonediary` is Device Owner.
- [ ] Managed policy applies and reads back restrictions, package governance, Lock Task, DNS, VPN, and FRP state.
- [ ] Reapplying the same policy is idempotent.
- [ ] Removing a policy restores only Phone Diary-owned state.
- [ ] A failed or unavailable restoration blocks owner removal.
- [ ] A real reboot/process restart reconciles policy state.
- [ ] Ordinary-install behavior retains Android's visible permission and install confirmation UI.
- [ ] Silent updater behavior is verified only on the disposable Device Owner device, including one curated package if configured and the no-prompt path under `DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY`.
- [ ] Native suspension behavior is verified on the target OEM/API level: launch blocking, Recents/split-screen/PiP behavior, notifications, exemptions, and the platform's visible suspension explanation. The source does not claim a custom Phone Diary `SuspendDialogInfo` because that public API is unavailable.
- [ ] Private DNS is verified on Wi-Fi and cellular, including captive-portal fallback and restoration after validated connectivity returns.
- [ ] Always-on VPN lockdown, Phone Diary exemption, tunnel drop behavior, tethering enforcement, and read-back are verified with the target VPN package.
- [ ] FRP recovery behavior is verified on the target OEM/API level using authorized parent Google identities; email-shaped policy input alone is not proof of Recovery Mode authentication.
- [ ] Remote offboarding requires a valid signed, unexpired, device-bound command and does not wipe the device.

The shared handset must not be factory-reset or provisioned merely to satisfy this record. If ADB is offline or times out, record the blocker and leave the device unchanged.

## Release evidence

Verified release artifact from the current checkout:

- APK: `/home/freya/Projects/phone-diary/android/app/build/outputs/apk/release/app-release.apk`
- Published copy: `/home/freya/Projects/fdroid-repo-public/repo/com.jeffers.phonediary_2026120411.apk`
- Package: `com.jeffers.phonediary`
- Version: `0.5.8` / version code `2026120411`
- Size: `37523282` bytes
- SHA-256: `f02b20a8e02e77a5b4e0b752a9a4f160e69bea2042de1fbd66f5c41dd6efe9fb`
- `tools/build-release.sh`: passed; release signer matched the owner-only keystore and the APK was not debuggable.
- F-Droid watcher: indexed the APK with the same digest and size.
- Public F-Droid index: `https://fdroid.freyajeffers.rocks/repo/index-v2.json` records version `0.5.8`, code `2026120411`, and the same digest.
- Public APK: `https://fdroid.freyajeffers.rocks/repo/com.jeffers.phonediary_2026120411.apk` returned HTTP 200 and the same SHA-256.

No release credential values are stored in this repository or this record.

No consent write, factory reset, Device Owner removal, or VPN lockdown was performed as part of this verification. The four forward-only schema migrations were applied to the linked hosted Supabase project and verified by remote migration history.
