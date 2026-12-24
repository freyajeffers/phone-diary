# 13 — Keeping the guard switched on (§24)

Time limits are enforced by an accessibility service. That service is the child's to switch
off, in two taps, and nothing an ordinary app can do prevents it. This document states what
each option actually buys, because "parental control" products routinely imply more.

## 24.1 What the child can do, and what notices it

| Escape | Detectable? | Preventable? |
|---|---|---|
| Switch the accessibility service off | **Yes**, at once | Only by a person; Device Owner can re-assert permitted services/keyboard/launcher, but Android 13+ ignores the secure-setting re-arm |
| Uninstall the app | Only if an ordinary-install admin was active (§24.4) | Only by Device Owner (`setUninstallBlocked`); an ordinary install can make Android ask |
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
**is** the owner, the watchdog re-asserts the permitted accessibility-services set and the
permitted keyboard/launcher before posting any notice. On Android 13+ that does **not** turn the
accessibility service back on: the enable switch is a user setting the owner cannot write, so
the watchdog reports "person action required" and leaves one receipt per hour. The app never
pretends the service is on.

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
the manual provisioning path. Each downloads the current public APK over HTTPS, verifies the APK's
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

### What the managed policy reaches beyond time limits

Once the phone is a Device Owner, the signed `device_owner` block can also reach three things
that are not user restrictions and not limits. They are additive: a policy that does not name
them changes nothing on the phone, and a block that is absent is a control that is off.

**Browsers.** `DevicePolicyManager.setApplicationRestrictions` writes a typed bundle into
Chrome, Brave and Edge: `DnsOverHttpsMode = "off"` so the browser obeys the Private DNS host
the policy already locks, `IncognitoModeAvailability = 1`, and — when the parent leaves them
on — `ForceGoogleSafeSearch` and `ForceYouTubeRestrict = 2`. The types matter: Chromium reads
`IncognitoModeAvailability` as an integer, so writing the string `"1"` would read as "no
preference" and leave incognito available while the portal said it was blocked. The bundle is
written for every named browser even when it is not installed yet;
`setApplicationRestrictions` keeps it for the install, which is what makes "block DoH in the
browser they install tomorrow" possible. **Firefox for Android is not listed**, because its
DNS-over-HTTPS setting is not exposed through managed configuration at all — the portal says
so rather than implying a control that does not exist. Removing the block from the policy
clears the bundle from every package this app configured, including packages the *previous*
policy named (the list is remembered for exactly that reason).

**Wi-Fi and cellular.** Five user restrictions (`no_add_wifi_config`, `no_airplane_mode`,
`no_data_roaming`, `no_config_mobile_networks`, `no_config_location`) work on every release
this app supports — the last one protects a prepaid eSIM profile and the mobile-data toggle.
On Android 13+ the policy can also set a Wi-Fi security floor
(`setMinimumRequiredWifiSecurityLevel`, so an open hotspot or an evil twin is refused) and an
SSID allowlist (`setWifiSsidPolicy`). On an older release those two calls do not exist: the
phone applies the restrictions, records `DO_WIFI_GUARDRAILS_UNSUPPORTED` in the child's own
receipt, and does **not** fail the whole policy — throwing away every other control because
one cannot be expressed on that release would leave the phone with no policy at all. Both
values are read back, and a value the platform changed counts as a failure.

**Android system updates.** `setSystemUpdatePolicy` holds Android's own update installs to an
overnight window (the platform accepts only clock times on the half hour), or freezes them
until a parent lifts the freeze. This is not the self-updater: app updates keep their own
schedule and channel. A pending update can be reported when it has carried a security patch
and waited longer than the policy's allowance (`getPendingSystemUpdate` →
`DO_OS_UPDATE_PENDING`); the default is 14 days and the validator caps the field at 90.

What is **not** claimed: none of this is a claim about an app that ignores managed
configuration, and none of it is visible in the phone's settings as a Phone Diary control —
the child sees the effect (no incognito, no open Wi-Fi, no update at 8am) and the receipt,
not a switch with this app's name on it.

## 24.4 The ordinary install: what Android 13 and OEM battery managers take away

The F-Droid build is the normal way this app is installed, and three things stand between
the child and a working guard that have nothing to do with this app's own code.

**Restricted settings (Android 13+, non-Play installs).** Android greys out the Accessibility
and Notification-access switches for an app it did not get from the Play Store until the user
allows restricted settings once, in App info → ⋮ → *Allow restricted settings*. F-Droid is on
the wrong side of that line, and the phone says nothing about it: the switch simply does not
move. The guard section now draws the three taps and a button that opens App info for *this*
package, while a grant is missing and the installer is not `com.android.vending`
(`device/InstallSource.kt`). The platform has no query for "already allowed", so the card's
copy is conditional and the card disappears as soon as either switch is on.

**OEM battery managers.** A phone that is not exempt from battery optimisation can have its
background work — the overnight sync, the guard's own wake-ups — stopped silently, which the
diary shows as a gap it cannot explain. While the exemption is not proven, the guard section
offers the platform's own dialog (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, which names this
package) and the manufacturer's own path from
`android/app/src/main/assets/oem-quirks.json` (`device/OemQuirks.kt`). A failed read is
`UNKNOWN` — guidance, never a claim that the phone is exempt — and an image without the
per-app dialog gets the battery list rather than a dead button. The catalogue is data so the
cross-OEM bench (W11-03) can diff what it tests against what shipped.

**One notice, and no resident service.** The plan's "consolidated transparent foreground
notification" is met by the one ongoing notice the app already keeps: the paused-limits
notification, a single channel and a single id, shown only when enforcement is actually off.
A permanent foreground service was deliberately not added. `docs/07-android-and-sync.md`
§15.1 allows a foreground service only where Android requires visible work, an
`AccessibilityService` may not start one from the background on API 31+, and a keep-alive
service that draws nothing would be exactly the kind of invisible process this project
refuses to run. The supported lever is the exemption dialog above; the receipt and the
guard's own heartbeat are how a stop becomes visible.

**One real deterrent, priced honestly.** `admin/UserSpaceAdmin` is a device-admin receiver
that requests **no policies**: it cannot lock, wipe, force a password or write a setting. It
is offered only when the phone is paired, has a published policy, is not a Device Owner, and
has not already accepted (`admin/UserSpaceAdminOffer`). Accepting makes Android ask before the
app is removed or switched off — Android's confirmation lists no capabilities, so the request
carries an explanation sentence — and the request and the deactivation are written to the
child's own receipt **and** queued as synced events (`ADMIN_DEACTIVATE_REQUESTED`,
`ADMIN_DEACTIVATED`; `AdminReceipts`), so a parent reading the diary sees the guard come off
rather than a phone that simply stopped. `ADMIN_ACTIVATED` stays on the phone: it is not in the
server's closed event vocabulary, and an unknown type would quarantine the whole batch. The
flag that says the admin is on is a cache the platform corrects on every read
(`UserSpaceAdminState`), and the expedited sync runs under `goAsync()` so it can finish after
the callback returns. It is deterrence, not enforcement: the child can still deactivate it, and
the receipt says that they did. A phone that never taps the button adds no admin at all, which
is why the `dumpsys deviceadmin` row in §24.6 is "0 until the child accepts".

## 24.5 Not claimed

- The child can still switch the service off for a while; re-arming restores it at the next
  check, which is up to a sync window.
- A determined child with a factory reset wins. FRP only makes it visible.
- No companion-APK watcher was built: it would detect `ACTION_PACKAGE_REMOVED` for this app,
  and it can be removed in the same way, so it buys detection at the cost of a second install.

## 24.6 Verification

| Claim | Evidence |
|---|---|
| A normal install requests no admin rights | `dumpsys deviceadmin` → 0 active admins until the child accepts the §24.4 offer; `dumpsys device_policy` → no device owner, on the installed build |
| An ordinary install is offered an admin only where it means something | `UserSpaceAdminOfferTest` — a Device Owner, an already-active admin, or a phone with no published policy is never offered |
| The ordinary-install admin receiver survives a manifest merge | `tools/verify-dpc-manifest.sh` DPC-09 (exported, `BIND_DEVICE_ADMIN`, `device_admin` metadata) with four negative controls |
| The restricted-settings guide appears only where the switch can be greyed out | `InstallSourceTest` (Play exempt, sideload and unknown installer restricted, pre-13 never) and `PermissionCardsTest` |
| Battery guidance never claims an exemption it did not read | `BatteryOptimizationTest` (failed read is `UNKNOWN`, which is guidance) and `OemQuirksTest` (the shipped catalogue parses, every vendor has steps, an unknown manufacturer falls back) |
| The re-arm decision never fires off-owner | `DeviceOwnerGuardTest` — owner+off re-arms; owner+on and non-owner do nothing |
| The watchdog's own decision | `LimitsWatchdogTest` — no limits is never "paused", master toggle alone is not enough |
| Provisioning works | **Not executed.** Doing so would have required a factory reset of the only test device, or leaving it unusable. Steps above are from the platform contract, not from a run. |
| The restricted-settings card, the battery card and the admin offer look right on a handset | **Not executed** in this card: the guides render on a device (`OnboardingRendersTest` covers the setup screen only) and the visual matrix does not paint the child home. The three composables are held by source contracts (`GuardGuidanceTest`) and by the shared semantics gate. |
| The §24.4 admin claim, the owner, the restrictions, the AppOps and the OEM baseline on a real phone | `tools/test-device-owner-hil.sh` — fifteen checks from one `adb shell` call, with the vendor's quirk matrix. **Not yet run on a handset:** the bench is gated on eight capture fixtures (`tools/fixtures/hil/`) and a negative control per rule, and `tools/hil/README.md` says plainly which half is proven. The rows above that the bench covers once a phone is attached are listed in `docs/release/device-owner-verification.md`. |

## 24.7 Reporting the ordinary-install admin state

The server cannot see the user-space admin from the receipt alone: `ADMIN_ACTIVATED` is
local-only by design, and the deactivation time is not in any server-readable payload. So
the phone reports the three facts it already computes (`UserSpaceAdminOffer`:
`isDeviceOwner`, `adminActive`, `hasPublishedPolicy`) plus the deactivation time as one new
closed-list capability, `device_admin`, sent in the same second call as `location_background`
and `envelope_v2` (`CapabilityReporter.OPTIONAL_CAPABILITIES`). The base report is unchanged,
so an older server refuses only that second call; the phone logs it and keeps every
capability it already reported.

Server contract (`rpc_report_capabilities_v1`, migration `20261224060000_device_admin_state_capability.sql`):

| state | meaning |
|---|---|
| `owner` | `isDeviceOwner` is true. Android does not ask before removal; ownership blocks it. Not an active admin. |
| `active` | not a device owner and `adminActive` is true. Android will ask before the app is removed or switched off — deterrence, not enforcement. |
| `inactive` | neither. No active admin and not a device owner; the offer may still exist. |

Payload (exactly these four keys):

| key | type | source |
|---|---|---|
| `isDeviceOwner` | boolean | `DeviceOwnerGuard.isOwner(context)` |
| `adminActive` | boolean | `DevicePolicyManager.isAdminActive(UserSpaceAdmin.component(context))` |
| `hasPublishedPolicy` | boolean | `PolicyStore(context).load() != null` |
| `deactivatedAt` | string (ISO-8601 UTC) or null | the deactivation the phone observed; set only when `adminActive` is false, null when it is true |

The server derives `state` from the payload (`owner` → `active` → `inactive`), so the
booleans are authoritative and the portal cannot show a state the phone did not report. It
refuses a payload with a missing key, a non-boolean, an active admin carrying a deactivation
time, or a non-admin capability carrying any payload at all. `deactivatedAt` is the time the
phone observed the deactivation, not the sync time; `checked_at` remains the report time.

The portal renders it as its own state, next to the guard, with the §24.4 wording when
`state` is `active`: "Android will ask before Phone Diary can be removed or switched off."
It must not say the phone's limits are unenforced when only removal deterrence is off — the
admin/removal-deterrence state is independent of the guard and the limits — and a phone that
never reports the capability shows nothing or "not reported", never an implied state.

Tests: `supabase/tests/90_device_admin_capability.sql` — round-trip of all four fields, the
derivation, the refusals, and the old-server path (the pre-migration closed list refuses only
the second call; the base lands before and after).
