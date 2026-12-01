# Device Owner verification record

**Date:** 2026-12-01
**Repository:** `/home/freya/Projects/phone-diary`
**Status:** source and CI gates pass; physical Device Owner gate remains blocked

## Verified without device mutation

- Android quality gate: `./tools/check-android.sh`.
- Android unit tests include policy planning, baseline ledger restoration, signed updater verification, package-installer outcomes, and remote unenrollment authorization.
- Portal Node tests and Supabase pgTAP tests pass.
- Device Owner writes are gated by `DeviceOwnerGuard.isOwner` and the Phase 1 lifecycle gate.
- Offboarding is fail-closed: it restores captured package, restriction, time, Lock Task, Private DNS, VPN, FRP, and system-app state with read-back checks before removing Device Owner.
- Ordinary-install paths do not call Device Owner-only APIs.
- Private DNS policies are rejected when the existing `off` state cannot be restored through the available Android API.

## Physical gate

The exact test serial is `127.0.0.1:3000`. The repository must not claim these checks until a disposable managed test device is reachable:

- [ ] `dumpsys device_policy` proves `com.jeffers.phonediary` is Device Owner.
- [ ] Managed policy applies and reads back restrictions, package governance, Lock Task, DNS, VPN, and FRP state.
- [ ] Reapplying the same policy is idempotent.
- [ ] Removing a policy restores only Phone Diary-owned state.
- [ ] A failed or unavailable restoration blocks owner removal.
- [ ] A real reboot/process restart reconciles policy state.
- [ ] Ordinary-install behavior retains Android's visible permission and install confirmation UI.
- [ ] Silent updater behavior is verified only on the disposable Device Owner device.
- [ ] Remote offboarding requires a valid signed, unexpired, device-bound command and does not wipe the device.

The shared handset must not be factory-reset or provisioned merely to satisfy this record. If ADB is offline or times out, record the blocker and leave the device unchanged.

## Release evidence

Verified release artifact from the current checkout:

- APK: `/home/freya/Projects/phone-diary/android/app/build/outputs/apk/release/app-release.apk`
- Published copy: `/home/freya/Projects/fdroid-repo-public/repo/com.jeffers.phonediary_2026120113.apk`
- Package: `com.jeffers.phonediary`
- Version: `0.5.2` / version code `2026120113`
- Size: `32713731` bytes
- SHA-256: `1fae74f9983762be5d99f56dc2434fa9ece65f70a997a2facde0818f9a5351cc`
- `tools/build-release.sh --no-daemon`: passed; release signer matched the owner-only keystore and the APK was not debuggable.
- `tools/verify-published.sh`: passed for every Phone Diary APK in the repository.
- Local F-Droid index: records the same size, digest, version, and signer.
- Public F-Droid index: `https://fdroid.freyajeffers.rocks/repo/index-v2.json` returned the same version and digest in the signed-in browser session.
- Public APK: `https://fdroid.freyajeffers.rocks/repo/com.jeffers.phonediary_2026120113.apk` returned HTTP 200, Android APK content type, `32713731` bytes, and the same SHA-256.

No release credential values are stored in this repository or this record.

No production migration, policy mutation, consent write, factory reset, Device Owner removal, or VPN lockdown is authorized by this document.
