# Product, scope, and constraints

> Part of the Phone Diary specification. Index: [README](../README.md) · §1, §2, §3, §11

## 1. Product definition

Build a privacy-first Android family-safety product combining:

1. **Preventive parental controls**, comparable to the publicly documented Aura feature set: per-app and category limits, schedules/bedtime/focus time, website/content controls, a parent-controlled pause, bonus time, and reports.
2. **A transparent Phone Diary**, derived from the attached MacroDroid package: visible activity/event diary, context snapshots, explicit local requests, controlled exports, and health/status reporting.
3. **A parent app and backend**, allowing a parent account to manage enrolled child devices, publish policies, receive summarized alerts, and issue auditable requests.

The product is not a covert surveillance tool. Covert capture, hidden monitoring, and bypassing Android consent are not implementation targets. The supported equivalent is transparent, permission-scoped monitoring: visible status and indicators, native Android permission requests presented during onboarding, a policy that states which categories are collected, separate controls for usage, notification text, screen text, and location, and auditable access and retention. Consent is revocable and must be renewed after a material scope or policy change. Android runtime permissions and APIs that require a fresh system confirmation remain mandatory.

Screen text is the one capability that had to be argued for rather than assumed (§22.2, decided 2026-11-22). It is now an ordinary collection category — required by policy rather than gated by a separate prompt — and the transparency that makes it defensible is structural rather than promised: the accessibility service is listed in Android's settings and cannot be hidden, the child's own screen states what is recorded, password fields are skipped before their text is read, blocked apps are skipped before traversal, each capture is capped at 2 KB, and the block list is visible to the child. The app must not silently record audio/video, read passwords or arbitrary app databases, bypass Android privacy indicators, or defeat device security.

### Product principles

- **Local-first:** enforcement continues when the network is unavailable; the backend is for policy distribution, synchronization, alerts, and recovery.
- **Visible enforcement:** the child device shows its active policy, blocked-app/site explanation, pause state, and recording/privacy indicators.
- **Least privilege:** request only permissions needed for enabled modules. `QUERY_ALL_PACKAGES` and All Files Access are not ordinary-install defaults; the reviewed Device Owner mode is the explicit exception for package metadata needed to reconcile managed-package state, and this project distributes through F-Droid/direct APK rather than Google Play.
- **Onboarding permissions:** explain each enabled capability before launching its native Android permission dialog or special-access Settings page; users may skip, continue with reduced functionality, and retry from Settings.
- **Parent authority with child transparency:** parent approval is required for policy changes, but the child device receives clear status and event notices.
- **Evidence over claims:** every event distinguishes observed, inferred, requested, completed, failed, unavailable, and permission-blocked states.
- **Safe failure:** if policy freshness expires, fail to a documented local policy rather than silently expanding access or locking the child out of essential functions.

## 2. Verified inputs

### Attached MacroDroid package

The package contains eight `.macro` exports, `README.md`, and `validation.json`. The README says the package has not been installed or tested on a phone; the validator passing is not device verification.

| Module | Capability to translate into product requirements |
|---|---|
| `01_Activity` | Foreground-app transitions, install/update/remove, screen/unlock, keyboard visibility, camera/mic usage state, connectivity/settings, charging, battery saver, rotation/theme/DND, fold state, activity estimates, selected folder changes, heartbeat. |
| `02_Communications` | Notification source/ID, cellular call lifecycle, SMS metadata, exposed media-session events. Text capture defaults off. |
| `03_Environment` | Periodic/manual context snapshot: optional location, sensor readings, battery/network/display/audio state, usage totals. Missing sensors are explicit unavailable values. |
| `04_Audio` | Manual, visible, confirmed microphone clip capped at 30 seconds; no claim of success until a playable file exists. |
| `05_Video` | Manual, visible, confirmed rear-camera HD clip capped at 30 seconds; Android restrictions can block capture. |
| `06_Remote_Requests` | Authenticated remote request posts a visible notification; the person holding the device reviews and taps the action. |
| `07_Access_Hub` | Local access to diary log/files/photos. |
| `08_Drive_Export` | Explicit export of the current log/media through the normal Drive UI. |

Important limitations in the source package: it cannot exhaustively record phone operations; it does not capture passwords, arbitrary app databases, complete browser history, per-packet traffic, hidden screens, VoIP audio, or covert continuous recording. Android background camera/microphone, screen projection, Doze, battery management, permission revocation, and secure windows create unavoidable gaps.

### Existing workspace assets

`/home/freya/Projects` is a projects directory, not currently a Git repository. Relevant existing projects are:

- `NotiMind-Lite/` — Kotlin/Compose Android app with Room, notification listener, Direct Boot, encrypted exports, Firebase/Supabase integration, and mature testing/documentation conventions.
- `pantrycraft/` — Kotlin/Compose Android app with SQLCipher Room, KeyStore protection, WorkManager, CameraX, local-first constraints, and device verification practices.
- `canvas-mcp/` — Python MCP/backend service with authenticated IPC, HTTP/SSE, health reporting, and user-scoped systemd deployment.
- `filesystem-rag-mcp/`, `humanize-mcp/`, `usurp/`, `firecrawl/`, `plaigarism/`, `lizard/`, `hedgehog/` — unrelated service, research, curriculum, and tooling repositories.
- `fdroid-repo-public/` — local F-Droid repository and serving infrastructure.
- `NotiMind-Lite-backups/` — backup artifacts; do not use as a source tree.
- `aur_repos_n100.other/`, `metadata/`, `repo/`, `srclibs/`, `tmp/`, `usurp.local/` — supporting or auxiliary directories.

Reuse patterns, not source code by default. The new project must have its own package name, threat model, schema, permissions review, and release identity.

## 3. Scope boundaries

### MVP (release 0.1)

- Parent account and family creation.
- First-launch onboarding with native permission requests and special-access guidance for only the MVP modules enabled by the user.
- Child-device enrollment with a visible pairing flow and revocation.
- Device inventory and health: last check-in, policy version, permission status, battery, connectivity, local enforcement status.
- App usage summaries from `UsageStatsManager` where available.
- Daily per-app/category budgets and schedules.
- Parent-controlled pause with explicit child-device notification and local fallback behavior.
- Bedtime/focus mode with an allowlist for phone, emergency, accessibility, and parent-approved educational apps.
- Local block screen with reason, remaining time, and request-more-time action.
- Local encrypted event store and bounded retention.
- Offline policy cache, signed policy versions, idempotent sync, and audit trail.
- Parent dashboard for policy editing, usage reports, device health, and approvals.
- No message-body capture, audio/video capture, remote screenshot, or remote camera in MVP.

### Release 0.2

- Browser/domain controls through a reviewed local VPN/DNS filtering design.
- Content categories and custom domains.
- Bonus time and child requests with parent approval.
- Diary activity events: app transitions, screen state, connectivity, charging, policy changes, permission changes, and heartbeat.
- Optional notification metadata with one-time informed per-device consent, a package allow/deny list, and a visible status indicator; body text remains off by default.
- Context snapshots with coarse location opt-in and sensor availability reporting.
- Export to encrypted local archive and user-selected storage provider.

### Release 0.3

- Explicit on-device photo/screenshot workflow using the enabled consent category plus any Android-mandated system confirmation.
- Optional short audio/video capture after the enabled consent category is granted, with visible indicators, hard duration limits, local-first storage, automatic expiry, and a Settings kill switch. A fresh per-request app prompt is not required when valid consent remains active, but Android-mandated runtime/API confirmations cannot be suppressed.
- Remote request queue with expiration, one-time nonce, audit entries, clear child-device UI, and enforcement of the device's current consent state.
- Advanced reports, anomaly flags, and family-wide pause.

### Explicitly out of scope unless a later legal/product review authorizes it

- Hidden microphone/camera/screen capture.
- Keylogging, password capture, arbitrary chat/database extraction, or decrypted message surveillance.
- Root, Shizuku, exploit, accessibility abuse, or device-owner bypass intended to evade user consent or platform policy.
- Location history retained indefinitely.
- “AI risk” conclusions presented as facts without explainable evidence and a human review path.

## 11. Known blockers and assumptions

- No new repository implementation exists yet; this document is the first project artifact.
- The attached MacroDroid exports are structurally described as valid by their package README/metadata, but their device behavior is unverified here.
- The exact legal jurisdiction, child age range, target Android minimum version, distribution channel, pricing, and backend hosting preference are not specified and must be decided in Phase 0.
- Aura feature references are based on its public parental-controls page and are treated as product inspiration, not as a claim of feature parity or access to proprietary implementation.
