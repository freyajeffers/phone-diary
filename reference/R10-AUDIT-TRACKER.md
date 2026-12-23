# R10 audit tracker — W12-02

**Source:** Packet 21 `reference/R10-AUDIT-CONSOLIDATION.md`.
**K1 gate:** `KB-W12-02K1` verified complete from Kanban run 254; board status remains stale `todo` after done→triage bookkeeping. See `reference/R10-W12-02-WORKMAP.md` for evidence.

| Audit ID | Severity | W12-02 | Owner stream | Evidence pointer |
|---|:---:|---|---|---|
| **R10-08** | P1 | **OPEN — W12-02 backlog** | **backend/API/data/security** | `R10-AUDIT-CONSOLIDATION.md:L20`; `W12-02:18,77,246,271`; `Packets 14,15,17`; `R3-07`; `R9-SM-03` |
| **R10-09** | P1 | **OPEN — W12-02 backlog** | **backend/API/data/security** | `R10-AUDIT-CONSOLIDATION.md:L21`; `Packets 10,11,13,16,18,20`; `W12-02`/`W12-02E`/`W12-02G`; `W12-02I/*.kt` |
| **R10-10** | P1 | **OPEN — W12-02 backlog** | **backend/API/data/security** | `R10-AUDIT-CONSOLIDATION.md:L22`; `W12-02E:12,17,72,103`; `W12-02:265`; `R9-WO-01` |
| **R10-11** | P2 | **OPEN — W12-02 backlog** | **backend/API/data/security** | `R10-AUDIT-CONSOLIDATION.md:L23`; `Packet 10:290`; `SPRINT-0:21`; `R9-PG-03` |
| **R10-ADV8-06** | P1 | **OPEN — W12-02 backlog** | **mobile/desktop/cross-surface** | `R10-AUDIT-CONSOLIDATION.md:L34`; `W12-02I/SmsLogCollector.kt:69-97`; `CallLogCollector.kt:60-88`; `NotificationCollector.kt:41-133`; `AppGuardService.kt:252-329` |
| **R10-ADV8-07** | P1 | **OPEN — W12-02 backlog** | **mobile/desktop/cross-surface** | `R10-AUDIT-CONSOLIDATION.md:L35`; `PauseScope.kt:19-33`; `DeviceOwnerGovernance.kt:332-369`; `DeviceOwnerPolicyController.kt:246-260`; `BlockActivity.kt:167-174` |
| **R10-ADV8-08** | P1 | **OPEN — W12-02 backlog** | **mobile/desktop/cross-surface** | `R10-AUDIT-CONSOLIDATION.md:L36`; `NetworkPolicy.kt:81-108,143-188,322-355`; `DeviceOwnerDecision.kt:43-44`; `policy.schema.json:231-277` |
| **R10-ADV8-09** | P1 | **OPEN — W12-02 backlog** | **mobile/desktop/cross-surface** | `R10-AUDIT-CONSOLIDATION.md:L37`; `W12-02I/DeviceOwnerRemoteActions.kt:52-80`; `policy.schema.json:33-47,221-230`; `GovernanceControllers.kt:33-46`; `CommandApplier.kt:152-171` |
| **R10-ADV8-10** | P1 | **OPEN — W12-02 backlog** | **backend/API/data/security** | `R10-AUDIT-CONSOLIDATION.md:L38`; `20261123093000_family_home.sql:16-26,37-91,124-180`; `LocationCollector.kt:53-89,323-335` |
| **R10-ADV8-11** | P1 | **OPEN — W12-02 backlog** | **backend/API/data/security** | `R10-AUDIT-CONSOLIDATION.md:L39`; `W12-02:322`; `W12-02G:33`; `20261122015555_audit_chain.sql:220-225` |
| **R10-ADV8-12** | P2 | **OPEN — W12-02 backlog** | **mobile/desktop/cross-surface** | `R10-AUDIT-CONSOLIDATION.md:L40`; `W11-02:16,19,24`; `W12-02I/VoiceCheckInService.kt:41-82`; `QrPairingAndCheckInCamera.kt:25-54` |
| **R10-ADV1-05** | P1 | **OPEN — W12-02 backlog** | **mobile/desktop/cross-surface** | `R10-AUDIT-CONSOLIDATION.md:L50`; `DeviceOwnerDecision.kt:43-45`; `ManagedDevicePolicy.kt:23,32-35` |
| **R10-ADV1-07** | P1 | **OPEN — W12-02 backlog** | **mobile/desktop/cross-surface** | `R10-AUDIT-CONSOLIDATION.md:L51`; `DeviceOwnerGovernance.kt:200-238,371-380`; `UsageDay.kt:22-35`; `UsageLedger.kt:22-42,100-107`; `BonusStore.kt:48-67`; `DeviceOwnerScheduleCoordinator.kt:54-60,147-155` |
| **R10-ADV1-08** | P1 | **OPEN — W12-02 backlog** | **mobile/desktop/cross-surface** | `R10-AUDIT-CONSOLIDATION.md:L52`; `DeviceOwnerDecision.kt:6-47` |
| **R10-ADV2-05** | P1 | **OPEN — W12-02 backlog** | **mobile/desktop/cross-surface** | `R10-AUDIT-CONSOLIDATION.md:L61`; `ParentUpdateNotifier.kt:45-53`; `LimitHeadsUp.kt:152-166`; `LimitsWatchdog.kt:30-38`; `VoiceCheckInService.kt:55-60` |
| **R10-ADV2-06** | P1 | **OPEN — W12-02 backlog** | **mobile/desktop/cross-surface** | `R10-AUDIT-CONSOLIDATION.md:L62`; `android/app/build.gradle.kts:99-105`; `NotificationCollector.kt:132`; `AppGuardService.kt:294,299,632,653`; `SyncWorker.kt:241-291` |
| **R10-ADV2-07** | P1 | **OPEN — W12-02 backlog** | **mobile/desktop/cross-surface** | `R10-AUDIT-CONSOLIDATION.md:L63`; `AndroidManifest.xml:208-232`; `ScreenStateReceiver.kt:38-58`; `W05-01:24,37` |
| **R10-ADV2-08** | P1 | **OPEN — W12-02 backlog** | **mobile/desktop/cross-surface** | `R10-AUDIT-CONSOLIDATION.md:L64`; `DeviceOwnerDecision.kt:6-47`; `DeviceOwnerPolicyController.kt:19-30,63-102` |
| **R10-NET-03** | P1 | **OPEN — W12-02 backlog** | **mobile/desktop/cross-surface** | `R10-AUDIT-CONSOLIDATION.md:L72`; `NetworkPolicy.kt:322-355`; `W08-02:34` |
| **R10-NET-04** | P1 | **OPEN — W12-02 backlog** | **mobile/desktop/cross-surface** | `R10-AUDIT-CONSOLIDATION.md:L73`; `SelfUpdateRepository.kt:31,113-124,151-223`; `SelfUpdateInstaller.kt:39-45`; `SilentUpdaterWorker.kt:63-65,100,119` |
| **R10-NET-05** | P1 | **OPEN — W12-02 backlog** | **mobile/desktop/cross-surface** | `R10-AUDIT-CONSOLIDATION.md:L74`; `PushWake.kt:13-29`; `PushWakeHandler.kt:4-24`; `UnifiedPushService.kt:13-48`; `UnifiedPushRegistrar.kt:59-67,144-176`; `SyncWorker.kt:131-142`; `deliver.js:121-128,179-201` |
| **R10-NET-06** | P1 | **OPEN — W12-02 backlog** | **mobile/desktop/cross-surface** | `R10-AUDIT-CONSOLIDATION.md:L75`; `W07-01:13,23`; `02-KANBAN-TASK-PLAN.md:120` |
| **R10-NET-07** | P2 | **IMPLEMENTED — safeInternalFetch + HTTP security regression tests; commit: `f64704b3d563e7f5eec66545569d95465a3f7b2b`; tests: `node --test portal/test/safe-internal-fetch.test.mjs portal/test/security-headers.test.mjs portal/test/policy-signing.test.mjs`; result: PASS (15/15)** | **web/frontend** | `R10-AUDIT-CONSOLIDATION.md:L76`; `portal/src/session.js:115-119`; `portal/src/index.js:464,481,1225-1228,2195-2209`; `policy-signing.js:33-38`; `http-security.js:21-40` |
| **R10-A4-04** | P1 | **OPEN — W12-02 backlog** | **mobile/desktop/cross-surface** | `R10-AUDIT-CONSOLIDATION.md:L84`; `AppGuardService.kt:171-197,252-288`; `accessibility_service_config.xml:13-18` |
| **R10-A4-06** | P1 | **OPEN — W12-02 backlog** | **mobile/desktop/cross-surface** | `R10-AUDIT-CONSOLIDATION.md:L85`; `LimitsWatchdog.kt:71,89-95`; `PermissionCards.kt:114,142,182-186`; `ConsentAccessSection.kt:236`; `SelfUpdateInstallReceiver.kt:45-46,142-160,189-195`; `AndroidManifest.xml:184-189` |
| **R10-A4-07** | P1 | **OPEN — W12-02 backlog** | **mobile/desktop/cross-surface** | `R10-AUDIT-CONSOLIDATION.md:L86`; `NotificationCollector.kt:41-133`; `EventStore.kt:47-49,98-101` |
| **R10-A4-08** | P2 | **OPEN — W12-02 backlog** | **mobile/desktop/cross-surface** | `R10-AUDIT-CONSOLIDATION.md:L87`; `BackupTransfer.kt:44-46`; `MainActivity.kt:909-935`; `BackupService.kt:472-480`; `VoiceCheckInService.kt:64-110`; `QrPairingAndCheckInCamera.kt:36-54` |
| **R10-A4-09** | P2 | **OPEN — W12-02 backlog** | **mobile/desktop/cross-surface** | `R10-AUDIT-CONSOLIDATION.md:L88`; `MainActivity.kt:356,477-498`; `BackupAccessibility.kt:214-243`; `W07-02:26-29` |
| **R10-SC-05** | P1 | **OPEN — W12-02 backlog** | **backend/API/data/security** | `R10-AUDIT-CONSOLIDATION.md:L98`; `tools/backup/verify-restore.sh:25,61-64`; `tools/migrate/run.sh:11`; `tools/capacity/run.sh:17,85`; `.github/workflows/ci.yml:39` |
| **R10-SC-06** | P1 | **OPEN — W12-02 backlog** | **backend/API/data/security** | `R10-AUDIT-CONSOLIDATION.md:L99`; `android/settings.gradle.kts:1-15`; `android/build.gradle.kts:6`; `android/app/build.gradle.kts:149-187` |
| **R10-SC-07** | P1 | **OPEN — W12-02 backlog** | **backend/API/data/security** | `R10-AUDIT-CONSOLIDATION.md:L100`; `.github/workflows/ci.yml:61,129,189-191`; `tools/test-functions.sh:12-37` |
| **R10-SC-08** | P2 | **IMPLEMENTED — root/portal ignore-scripts, exact direct pins, npm audit CI gate; commit: `f64704b3d563e7f5eec66545569d95465a3f7b2b`; tests: `python3 tools/check-portal-deps.py && python3 tools/test_check_portal_deps.py`; result: PASS (14 checks)** | **web/frontend** | `R10-AUDIT-CONSOLIDATION.md:L101`; `package.json:4`; `portal/package.json:14-24`; `portal/package-lock.json` |
| **R10-SC-09** | P2 | **OPEN — W12-02 backlog** | **mobile/desktop/cross-surface** | `R10-AUDIT-CONSOLIDATION.md:L102`; `W04-01:3,21,24,30`; `tools/build-release.sh:45,62-63`; `tools/android-env.sh:23` |
| **R10-A6-02** | P1 | **OPEN — W12-02 backlog** | **backend/API/data/security** | `R10-AUDIT-CONSOLIDATION.md:L110`; `deploy/systemd/pd-stack-firewall.service:21-34`; `supabase/config.toml:40,404`; `tools/migrate/run.sh:20-21` |
| **R10-A6-03** | P1 | **OPEN — W12-02 backlog** | **backend/API/data/security** | `R10-AUDIT-CONSOLIDATION.md:L111`; `portal/run.sh:41-46,90-92`; `deploy/fdroid-watcher.py:2,29-31`; `deploy/systemd/` |
| **R10-A6-04** | P1 | **OPEN — W12-02 backlog** | **backend/API/data/security** | `R10-AUDIT-CONSOLIDATION.md:L112`; `portal/src/index.js:367,899,915,1046,1080,2916`; `portal/src/session.js:199` |
| **R10-A6-05** | P1 | **OPEN — W12-02 backlog** | **backend/API/data/security** | `R10-AUDIT-CONSOLIDATION.md:L113`; `tools/embed-events.mjs:36`; `supabase/functions/notify-push/index.ts:81,102,113,118` |
| **R10-A6-07** | P1 | **OPEN — W12-02 backlog** | **backend/API/data/security** | `R10-AUDIT-CONSOLIDATION.md:L114`; `20261122031108_push_endpoints.sql:22-28`; `W06-01:21,42` |
| **R10-A6-08** | P1 | **OPEN — W12-02 backlog** | **backend/API/data/security** | `R10-AUDIT-CONSOLIDATION.md:L115`; `portal/src/lib/embed.js:19-20,105-128`; `W10-01:19-23` |
| **R10-A6-09** | P1 | **OPEN — W12-02 backlog** | **backend/API/data/security** | `R10-AUDIT-CONSOLIDATION.md:L116`; `tools/build-release.sh:64-65`; `link-project.sh:29`; `publish-policy.sh:46-48,101-116`; `publish-location-policy.sh:31-35,50`; `dev-seed.sh:52-65,159-167` |
| **R10-A6-10** | P2 | **OPEN — W12-02 backlog** | **backend/API/data/security** | `R10-AUDIT-CONSOLIDATION.md:L117`; `tools/signing/generate-key.sh:30-47`; `run-backup.sh:14-21`; `build-release.sh:20-31`; `docs/03-backend-operations.md:64` |

## Tracker reconciliation

- Rows: 41 total (33 P1, 8 P2).
- Unique IDs: 41; duplicates: 0.
- Every row has exactly one owner stream; no unassigned row.
- W12-02 is the execution column; implementation status must be changed from `OPEN — W12-02 backlog` only with test/evidence recorded by the owner.
