# The 10-second HIL bench

`tools/test-device-owner-hil.sh` reads seven facts off an attached phone in one `adb shell`
call and prints a pass/fail table. It is the physical half of the Device Owner story: every
claim in `docs/13-guard-hardening.md` §24.6 that says "on the handset" is what this script
reads, and `docs/release/device-owner-verification.md` keeps the outputs.

It never writes to the phone — no `dpm`, no `pm`, no settings, no installs — so it is safe to
run on the child's actual handset.

## Running it

```bash
tools/test-device-owner-hil.sh                       # the one attached phone, tier autodetected
tools/test-device-owner-hil.sh --serial 192.168.1.48:35849
tools/test-device-owner-hil.sh --tier ordinary       # the §24.4 ordinary-install tier
tools/test-device-owner-hil.sh --allow-debug         # cycling a worktree debug build
tools/test-device-owner-hil.sh --expect-private-dns filter.example --expect-restriction no_factory_reset
tools/test-device-owner-hil.sh --capture /tmp/hil    # keep capture.txt, report.md, facts.json
tools/test-device-owner-hil.sh --from-capture /tmp/hil/capture.txt   # replay, no device
```

Exit codes: `0` every check passed (warnings allowed), `1` a check failed, `2` the bench
could not run (no device, no adb, bad arguments), `3` nothing failed but at least one fact
could not be read.

**Exit 3 is a real result.** A phone whose `dumpsys` did not print what this build expects is
not a pass, and it is not a failure of the phone either. It is a bench that has not been
taught that image yet — capture it (`--capture`) and the fixture set grows by one.

## The fifteen checks

| Check | Probe | What it reads | A failure means |
| :--- | :--- | :--- | :--- |
| HIL-01 | identity | `getprop` manufacturer/model/sdk | the phone did not answer `getprop` |
| HIL-02 | identity | `dumpsys package com.jeffers.phonediary` | the app is not installed under this name |
| HIL-03 | identity | package flags | a `DEBUGGABLE` or `TEST_ONLY` build on a family phone |
| HIL-04 | device_policy | `dpm list-owners`, `dumpsys deviceadmin` | the owner is not Phone Diary (or an ordinary install has an admin) |
| HIL-05 | device_policy | owner flags, `affiliationIds` | the owner is not `Affiliated` |
| HIL-06 | device_policy | user restrictions | `no_config_date_time` (always set) is missing |
| HIL-07 | device_policy | uninstall block, user-control list | uninstall is not blocked |
| HIL-08 | connectivity | `private_dns_mode`, `private_dns_specifier` | strict hostname not set when one was expected |
| HIL-09 | packages | `dumpsys package` states | an OEM baseline package is suspended, hidden or disabled |
| HIL-10 | appops | `ACCESS_RESTRICTED_SETTINGS` | the accessibility toggle stays greyed out (API 33+) |
| HIL-11 | appops | `GET_USAGE_STATS` | the guard cannot measure usage, so nothing is enforced |
| HIL-12 | listeners | `enabled_notification_listeners` | notification records stop arriving (a warning) |
| HIL-13 | jobscheduler | doze whitelist, standby bucket | the overnight sync may be killed (a warning) |
| HIL-14 | budget | elapsed time of the read | the read took longer than 10 seconds |
| HIL-15 | identity | the shipped `oem-quirks.json` | the vendor is not in the catalogue |

Three rules the verdicts keep, because a bench that gets them wrong is worse than none:

1. **Absence is not evidence.** A PASS is written only from text that was read; anything
   unreadable is UNKNOWN, and UNKNOWN is exit 3.
2. **A failure names a fact and its evidence.** "`no_config_date_time` is missing" is a
   failure because the phone printed a restriction list without it. A phone that printed no
   list at all is UNKNOWN — `dumpsys` differs across OEM images and releases.
3. **Guidance is not enforcement.** The battery exemption and the notification listener are
   the app's job to ask for and the child's to grant, so they warn rather than fail.

## The OEM matrix

`android/app/src/main/assets/oem-quirks.json` is read by both the phone (`device/OemQuirks.kt`,
for the battery steps) and this bench (for the cross-OEM regression matrix). Per vendor it
carries:

- `protected_packages` — packages that image needs to place a call, type, or install anything.
  HIL-09 fails when one is present but suspended, hidden or disabled. **Absence is never a
  failure**: a Pixel has no Samsung dialer.
- `battery_settings` — the vendor's own battery page (`label`, optional `component`).
- `quirks[]` — `package_state` entries are asserted; `note` entries are printed and assert
  nothing, because no `adb` read can observe them (MIUI Autostart, Dual Messenger).

`python3 tools/hil/oem_matrix.py --check` refuses a catalogue whose vendor keys can never
match, whose package names are not package names, whose quirk ids repeat, or whose four bench
vendors (google, samsung, motorola, xiaomi) have nothing to diff. That is the "a stale
catalogue fails a gate" half of the card.

## Fixtures, and what they prove

`tools/fixtures/hil/<case>/capture.txt` is one saved capture; `expect.json` names the verdict
of every check, the exit code, and the phrases the report must contain. Eight cases cover
API 31–36, four vendors, both tiers, a debug cycle, and a phone that answered nothing.

**Provenance, honestly.** No handset was attached when this harness was built, so these
fixtures were written from the `dumpsys`/`getprop`/`appops` formats this bench claims to
understand — they are not captures from real phones. What the fixture gate therefore proves
is the *decision layer*: which states are violations, that an unreadable dump is UNKNOWN and
never a pass, and that each rule can be seen to fail (every fixture is mutated once in
`tools/test_hil_bench.py` and the verdict must flip). It does not prove that a particular
One UI or HyperOS build prints these shapes.

The fix for that is one command: run the bench on the phone with `--capture`, then replace
the closest fixture's `capture.txt` with the real one and update its `expect.json`. A real
capture also reveals any shape this build cannot parse, which is exactly the UNKNOWN the
report lists under "Not measured".

## Cycling a phone between bench runs

The plan for this card asked for a debug-only `android:testOnly="true"` manifest overlay so a
bench phone could be re-provisioned without a factory reset. It was not added, deliberately:

- `testOnly` makes every installer refuse the APK unless it passed `adb install -t`, which
  breaks the two flows this repository actually uses on the test handsets (`adb install -r`
  of a worktree debug build, and the F-Droid client's own update path). `tools/verify-dpc-manifest.sh`
  DPC-05 exists precisely because a `testOnly` release cannot be installed at all.
- The cycling the overlay was for already works: a debug build is `debuggable`, so
  `adb shell dpm remove-active-admin com.jeffers.phonediary/.admin.PhoneDiaryAdmin` removes the
  admin, and re-provisioning is the same `generate_device_owner_qr.py` square as any other
  device-owner install. No factory reset is involved either way.
- The debug-only surface that *is* needed for bench work — enrolling, syncing and reading back
  without driving tap coordinates — already exists as `debug/DebugPairReceiver`.

What the bench still refuses to do on a shared phone is the destructive half: it never removes
Device Owner, never uninstalls, and never clears data. Those runs belong to the disposable
Waydroid image (`DeviceOwnerOnDeviceTest`).

## Offline gates

```bash
python3 tools/hil/oem_matrix.py --check     # the shipped catalogue is usable
python3 tools/test_hil_bench.py             # parsers, fixtures, negative controls, stub-adb
```

`tools/check-ci.sh` and `.github/workflows/ci.yml` run both. `PD_HIL_ADB` replaces adb with a
stub so the shell script's device path — serial resolution, the multiplexed read, the elapsed
time — is exercised without a phone; `--budget-ms` is how the 10-second claim is seen to fail.
`--print-probe-script` prints the script the device runs, and the suite executes it against
stub `getprop`/`dumpsys`/`appops`/`settings`/`am` binaries, so a typo in one `sed` expression
or a marker spelled differently fails here instead of leaving a section silently empty on a
handset.
