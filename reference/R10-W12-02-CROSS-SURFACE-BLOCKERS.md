# Round-10 W12-02 cross-surface blocker register

Date: 2026-12-24 (Pacific)

This register records the 22 rows owned by `mobile/desktop/cross-surface`. The Packet-21 original `reference/R10-AUDIT-CONSOLIDATION.md` is not present in this checkout; the executable workmap and its source pointers are therefore the reproduction references. No row is marked implemented without an end-to-end Android/runtime contract, the corresponding consumer contract, and regression evidence for matching validation, refusal/error state, and applied behavior.

| ID | Required parity contract not demonstrated in this checkout | Reproduction pointer | Next owner |
|---|---|---|---|
| R10-ADV8-06 | No compile-time non-overridable `CrisisSafetyFilter` is wired before every sensitive `EventStore.append()` path; no cross-collector silent-drop test. | `SmsLogCollector.kt`, `CallLogCollector.kt`, `NotificationCollector.kt`, `AppGuardService.kt` | mobile/desktop/cross-surface |
| R10-ADV8-07 | Emergency safety floor is not proven end-to-end with `ROLE_SMS`, resolved dialer, and 911/988/ICE affordances on both block surfaces. | `PauseScope.kt`, `DeviceOwnerGovernance.kt`, `DeviceOwnerPolicyController.kt`, `BlockActivity.kt` | mobile/desktop/cross-surface |
| R10-ADV8-08 | No persistent child-visible DNS/VPN degraded-state banner and no complete emergency-stop DNS/VPN teardown parity proof. | `NetworkPolicy.kt`, `DeviceOwnerDecision.kt`, `policy.schema.json` | mobile/desktop/cross-surface |
| R10-ADV8-09 | Remote `force_lock`, bedtime/Focus caps, and 15-minute emergency pause do not have a single producer-to-runtime contract test. | `DeviceOwnerRemoteActions.kt`, `GovernanceControllers.kt`, `CommandApplier.kt`, `policy.schema.json` | mobile/desktop/cross-surface |
| R10-ADV8-12 | Remote request quota/cooldown, emergency-stop refusal, and ephemeral `UserInitiatedUiToken` are not all enforced across voice and QR entry points. | `VoiceCheckInService.kt`, `QrPairingAndCheckInCamera.kt` | mobile/desktop/cross-surface |
| R10-ADV1-05 | VPN/private-DNS restrictions are conditional rather than the required shared fail-closed rule; default lockdown and browser DoH-off parity are unproven. | `DeviceOwnerDecision.kt`, `ManagedDevicePolicy.kt` | mobile/desktop/cross-surface |
| R10-ADV1-07 | Launcher suspension, emergency exclusions, trusted-clock/boot/time-zone anchoring, and alarm scheduling lack one parity matrix. | `DeviceOwnerGovernance.kt`, `UsageDay.kt`, `UsageLedger.kt`, `BonusStore.kt`, `DeviceOwnerScheduleCoordinator.kt` | mobile/desktop/cross-surface |
| R10-ADV1-08 | STRICT does not have regression evidence for both airplane-mode and mobile-network restrictions. | `DeviceOwnerDecision.kt` | mobile/desktop/cross-surface |
| R10-ADV2-05 | Parent, limit, watchdog, and voice notifications do not have a common private/secret visibility contract with generic public text. | `ParentUpdateNotifier.kt`, `LimitHeadsUp.kt`, `LimitsWatchdog.kt`, `VoiceCheckInService.kt` | mobile/desktop/cross-surface |
| R10-ADV2-06 | Release shrinking/log stripping is not proven for all listed call sites and redacted logging behavior. | `android/app/build.gradle.kts`, `NotificationCollector.kt`, `AppGuardService.kt`, `SyncWorker.kt` | mobile/desktop/cross-surface |
| R10-ADV2-07 | No isolated direct-boot receiver/Device-Protected Storage boot-marker drain contract is present and tested. | `AndroidManifest.xml`, `ScreenStateReceiver.kt` | mobile/desktop/cross-surface |
| R10-ADV2-08 | The five required STRICT restrictions do not have an exact read-back test covering every platform-supported branch. | `DeviceOwnerDecision.kt`, `DeviceOwnerPolicyController.kt` | mobile/desktop/cross-surface |
| R10-NET-03 | VPN signer pin, false self-allowlist default, and multi-network failure threshold are not one verified decision path. | `NetworkPolicy.kt` | mobile/desktop/cross-surface |
| R10-NET-04 | Self-update locking/deadline/throughput/index-age/network/redirect requirements lack one repository-to-installer regression chain. | `SelfUpdateRepository.kt`, `SelfUpdateInstaller.kt`, `SilentUpdaterWorker.kt` | mobile/desktop/cross-surface |
| R10-NET-05 | Wake dedup/rate limits, `sync_recheck_needed`, RFC 8291 delivery, and distributor package/signer pin lack producer/consumer parity evidence. | `PushWake.kt`, `PushWakeHandler.kt`, `UnifiedPushService.kt`, `UnifiedPushRegistrar.kt`, `SyncWorker.kt`, `deliver.js` | mobile/desktop/cross-surface |
| R10-NET-06 | Sneakernet signature domain, dual-key verification, bounded inflation, identity/TTL/base-hash checks, and applied event are not proven together. | `W07-01`, `02-KANBAN-TASK-PLAN.md:120` | mobile/desktop/cross-surface |
| R10-A4-04 | Accessibility window filtering and active-package/block checks lack a complete service-to-overlay regression. | `AppGuardService.kt`, `accessibility_service_config.xml` | mobile/desktop/cross-surface |
| R10-A4-06 | System-only Settings resolution, typed PackageInstaller target validation, and redundant receiver removal are not proven together. | `LimitsWatchdog.kt`, `PermissionCards.kt`, `ConsentAccessSection.kt`, `SelfUpdateInstallReceiver.kt`, `AndroidManifest.xml` | mobile/desktop/cross-surface |
| R10-A4-07 | Notification token bucket, flood marker, extras truncation, and timestamp clamp are not implemented as one append-boundary contract. | `NotificationCollector.kt`, `EventStore.kt` | mobile/desktop/cross-surface |
| R10-A4-08 | Backup-size/provider-warning/extras allowlist/audio orphan sweep/EXIF removal parity is not covered across all listed flows. | `BackupTransfer.kt`, `MainActivity.kt`, `BackupService.kt`, `VoiceCheckInService.kt`, `QrPairingAndCheckInCamera.kt` | mobile/desktop/cross-surface |
| R10-A4-09 | Autofill/IME opt-out, in-memory sensitive state, and sensitive clipboard metadata are not proven across Compose and accessibility flows. | `MainActivity.kt`, `BackupAccessibility.kt` | mobile/desktop/cross-surface |
| R10-SC-09 | The W04-01 minSdk/build-tools/fdroid digest and pinned-container double-build reproducibility contract is not present. | `W04-01`, `tools/build-release.sh`, `tools/android-env.sh` | mobile/desktop/cross-surface |

## Verification baseline

From `android/`:

```text
env JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64 ANDROID_HOME=/home/freya/Android/Sdk ANDROID_SDK_ROOT=/home/freya/Android/Sdk ./gradlew :app:testDebugUnitTest --tests 'com.jeffers.phonediary.admin.AdvHardeningTest' --tests 'com.jeffers.phonediary.admin.DeviceOwnerPolicyTest' --tests 'com.jeffers.phonediary.network.NetworkPolicyTest' --tests 'com.jeffers.phonediary.guard.VisibleWindowsTest' --tests 'com.jeffers.phonediary.update.FdroidUpdateTest' --no-daemon --console=plain
```

Result: `BUILD SUCCESSFUL` (113 actionable tasks; 38 executed, 75 from cache). This is a passing regression baseline, not proof that any blocked item is fixed. No hosted Supabase, physical-device, or production acceptance was run.
