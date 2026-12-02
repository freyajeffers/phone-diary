# 13 — Keeping the guard switched on (§24)

Time limits are enforced by an accessibility service. That service is the child's to switch
off, in two taps, and nothing an ordinary app can do prevents it. This document states what
each option actually buys, because "parental control" products routinely imply more.

## 24.1 What the child can do, and what notices it

| Escape | Detectable? | Preventable? |
|---|---|---|
| Switch the accessibility service off | **Yes**, at once | Only by Device Owner |
| Uninstall the app | **No** — no code runs in a package being removed | Only by Device Owner (`setUninstallBlocked`) |
| Clear the app's data | Partly (enrolment is gone on next sync) | Only by Device Owner |
| Safe mode / ADB disable | Yes, on next check-in | Only by Device Owner |
| Factory reset | Only as an absence afterwards | FRP flags it; cannot prevent |
| Airplane mode / power off | Looks identical to the two rows above | No |

The honest consequence: **silence is ambiguous.** The portal says so — *"the phone may be off,
out of signal, or the app may have been removed; the portal cannot tell these apart"* — rather
than accusing a child of uninstalling something.

## 24.2 What ships today (no provisioning)

- `LimitsWatchdog` posts a persistent notice on the handset while a policy has limits and the
  service is off, and clears it when the service returns. Wired on app resume and after every
  sync.
- The portal states the same fact on the device page ("These limits are not being enforced")
  and on the family card after three missed sync windows.
- Nothing is re-armed behind the child's back: the app cannot, and pretending otherwise would
  be the kind of claim this product refuses.

## 24.3 The Device Owner path (opt-in, behind provisioning)

Added in `admin/`: a `DeviceAdminReceiver` and `DeviceOwnerGuard`. On a phone where this app
**is** the owner, the watchdog re-adds its service to `ENABLED_ACCESSIBILITY_SERVICES` and sets
`ACCESSIBILITY_ENABLED=1` via `DevicePolicyManager.setSecureSetting` before posting any notice.
That is the only sanctioned way for an app to write those settings.

**A normal install is unaffected and asks for nothing** — verified on the handset: the receiver
is registered, `dumpsys deviceadmin` lists no active admins, and there is no device owner, so
`shouldRearm` is false and no write is attempted.

### Provisioning (a decision, once, with a factory reset)

```bash
# on a freshly reset phone, before adding any account:
adb shell dpm set-device-owner com.jeffers.phonediary/.admin.PhoneDiaryAdmin
adb shell dpm list-owners          # expect: Device Owner: com.jeffers.phonediary
```

#### Android Enterprise setup QR

For a QR-capable Android setup flow, use one of the generated payloads below instead of
typing the ADB command. Each downloads the current public APK over HTTPS, verifies the APK's
release certificate checksum, and selects the fully managed-device path through the app's DPC
callbacks. The only difference is the system-app policy:

- **System packages disabled:**
  `PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED=false`; Android may disable nonessential system
  apps during provisioning.

  <img alt="Phone Diary Device Owner QR with system packages disabled" src="assets/device-owner/device-owner-provisioning-system-apps-disabled.svg" width="320">

- **System packages enabled:**
  `PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED=true`; Android keeps all system apps enabled.

  <img alt="Phone Diary Device Owner QR with system packages enabled" src="assets/device-owner/device-owner-provisioning-system-apps-enabled.svg" width="320">

The exact JSON payloads scanned by Setup Wizard are preserved in
[`device-owner-provisioning-system-apps-disabled.json`](assets/device-owner/device-owner-provisioning-system-apps-disabled.json)
and
[`device-owner-provisioning-system-apps-enabled.json`](assets/device-owner/device-owner-provisioning-system-apps-enabled.json).
Regenerate the SVGs and payloads after publishing a new APK; never edit the QR by hand:

```bash
uv run --with 'qrcode>=7.4,<9' tools/generate_device_owner_qr.py \\
  --repo-dir "$HOME/Projects/fdroid-repo-public/repo" \\
  --download-base-url https://fdroid.freyajeffers.rocks/repo \\
  --output-dir docs/assets/device-owner
```

A separate [ADB command QR](assets/device-owner/device-owner-adb-command.svg) is included
for operators who already have the APK installed. It only displays the shell command; it
is not a Setup Wizard provisioning payload.

Constraints, all real:

- **It needs an unprovisioned device.** With accounts present, or more than one user,
  `set-device-owner` is refused.
- **It cannot be undone from the app in the field.** Removing the owner needs
  `clearDeviceOwnerApp()` from inside the app or a factory reset. This is why the shared test
  handset was not provisioned: verifying one write would have bricked the device for every
  other test.
- **F-Droid installs hit Android 14's restricted settings**: accessibility cannot be enabled
  until the user allows it for this app once, in App info.
- **It is not stealth.** The switch is visibly on and the phone's screen says limits are in
  force. A parent who chooses this knows the phone is managed; so does the child.

## 24.4 Not claimed

- The child can still switch the service off for a while; re-arming restores it at the next
  check, which is up to a sync window.
- A determined child with a factory reset wins. FRP only makes it visible.
- No companion-APK watcher was built: it would detect `ACTION_PACKAGE_REMOVED` for this app,
  and it can be removed in the same way, so it buys detection at the cost of a second install.

## 24.5 Verification

| Claim | Evidence |
|---|---|
| A normal install requests no admin rights | `dumpsys deviceadmin` → 0 active admins; `dumpsys device_policy` → no device owner, on the installed build |
| The re-arm decision never fires off-owner | `DeviceOwnerGuardTest` — owner+off re-arms; owner+on and non-owner do nothing |
| The watchdog's own decision | `LimitsWatchdogTest` — no limits is never "paused", master toggle alone is not enough |
| Provisioning works | **Not executed.** Doing so would have required a factory reset of the only test device, or leaving it unusable. Steps above are from the platform contract, not from a run. |
