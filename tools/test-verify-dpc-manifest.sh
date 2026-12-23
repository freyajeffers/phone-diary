#!/usr/bin/env bash
# Negative controls for tools/verify-dpc-manifest.sh.
#
# The gate's value is that it fails: a check that cannot reject a renamed admin receiver
# or a test-only manifest is decoration. This drives the *whole* script — argument
# handling, the aapt2/apksigner calls, the nine verdicts and the exit status — against
# stub tools, so each rejection is exercised without a device, an SDK, or an APK.
#
# The positive fixture mirrors the real aapt2 output for this app; the live run in
# tools/check-android.sh is what keeps the fixture honest about aapt2's format.
set -uo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
GATE="$HERE/verify-dpc-manifest.sh"
PINNED=4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723
DEBUG_CERT=00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff

WORK=$(mktemp -d "${TMPDIR:-/tmp}/pd-dpc-test.XXXXXX")
trap 'rm -rf "$WORK"' EXIT

STUB="$WORK/stub"
mkdir -p "$STUB"

cat > "$STUB/aapt2" <<'STUB_AAPT2'
#!/usr/bin/env bash
# Stands in for the SDK's aapt2: hands back whatever the current case wrote.
case "${1:-}" in
  dump)
    case "${2:-}" in
      badging) cat "$PD_DPC_FIXTURES/badging" ;;
      xmltree) cat "$PD_DPC_FIXTURES/manifest" ;;
      *) echo "stub aapt2: unexpected dump subject: ${2:-}" >&2; exit 2 ;;
    esac
    ;;
  *) echo "stub aapt2: unexpected command: ${1:-}" >&2; exit 2 ;;
esac
STUB_AAPT2

cat > "$STUB/apksigner" <<'STUB_APKSIGNER'
#!/usr/bin/env bash
# `apksigner verify --print-certs APK`. An empty fixture is an unsigned APK.
if [[ "${1:-}" != verify ]]; then
  echo "stub apksigner: unexpected command: ${1:-}" >&2
  exit 2
fi
if [[ -s "$PD_DPC_FIXTURES/certs" ]]; then
  cat "$PD_DPC_FIXTURES/certs"
else
  echo "DOES NOT VERIFY" >&2
  exit 1
fi
STUB_APKSIGNER
chmod +x "$STUB/aapt2" "$STUB/apksigner"

FIXTURES="$WORK/fixtures"
mkdir -p "$FIXTURES"
APK="$WORK/app.apk"
: > "$APK"

reset_fixtures() {
  PACKAGE_FIXTURE=com.jeffers.phonediary
  ADMIN_NAME="com.jeffers.phonediary.admin.PhoneDiaryAdmin"
  ADMIN_EXPORTED=true
  ADMIN_PERMISSION=true
  ADMIN_METADATA=true
  ADMIN_ACTION=true
  USER_NAME="com.jeffers.phonediary.admin.UserSpaceAdmin"
  USER_EXPORTED=true
  USER_PERMISSION=true
  USER_METADATA=true
  PROV_NAME="com.jeffers.phonediary.admin.GetProvisioningModeActivity"
  PROV_EXPORTED=true
  PROV_ACTION="android.app.action.GET_PROVISIONING_MODE"
  COMP_NAME="com.jeffers.phonediary.admin.PolicyComplianceActivity"
  COMP_EXPORTED=true
  COMP_ACTION="android.app.action.ADMIN_POLICY_COMPLIANCE"
  TEST_ONLY=0
  MIN_SDK_FIXTURE=33
  TARGET_SDK_FIXTURE=36
  DEBUGGABLE=0
  OVERLAY_PERMISSION=true
  ALL_FILES_PERMISSION=true
  CERT=$PINNED
}

write_fixtures() {
  sed -e "s|@@PACKAGE@@|$PACKAGE_FIXTURE|g" \
      -e "s|@@ADMIN_NAME@@|$ADMIN_NAME|g" \
      -e "s|@@USER_NAME@@|$USER_NAME|g" \
      -e "s|@@MIN@@|$MIN_SDK_FIXTURE|g" \
      -e "s|@@TARGET@@|$TARGET_SDK_FIXTURE|g" \
      -e "s|@@PROV_NAME@@|$PROV_NAME|g" \
      -e "s|@@PROV_ACTION@@|$PROV_ACTION|g" \
      -e "s|@@COMP_NAME@@|$COMP_NAME|g" \
      -e "s|@@COMP_ACTION@@|$COMP_ACTION|g" \
      "$WORK/template/manifest.in" > "$FIXTURES/manifest"

  if [[ "$ADMIN_EXPORTED" == true ]]; then
    sed -i 's|@@ADMIN_EXPORTED@@|true|' "$FIXTURES/manifest"
  else
    sed -i 's|@@ADMIN_EXPORTED@@|false|' "$FIXTURES/manifest"
  fi
  if [[ "$PROV_EXPORTED" == true ]]; then
    sed -i 's|@@PROV_EXPORTED@@|true|' "$FIXTURES/manifest"
  else
    sed -i 's|@@PROV_EXPORTED@@|false|' "$FIXTURES/manifest"
  fi
  if [[ "$COMP_EXPORTED" == true ]]; then
    sed -i 's|@@COMP_EXPORTED@@|true|' "$FIXTURES/manifest"
  else
    sed -i 's|@@COMP_EXPORTED@@|false|' "$FIXTURES/manifest"
  fi
  if [[ "$ADMIN_PERMISSION" == true ]]; then
    sed -i 's|@@ADMIN_PERMISSION@@|BIND_DEVICE_ADMIN|' "$FIXTURES/manifest"
  else
    sed -i 's|@@ADMIN_PERMISSION@@|NONE|' "$FIXTURES/manifest"
  fi
  if [[ "$ADMIN_METADATA" == true ]]; then
    sed -i 's|@@ADMIN_METADATA@@|android.app.device_admin|' "$FIXTURES/manifest"
  else
    sed -i 's|@@ADMIN_METADATA@@|android.app.not_the_admin_metadata|' "$FIXTURES/manifest"
  fi
  if [[ "$ADMIN_ACTION" == true ]]; then
    sed -i 's|@@ADMIN_ACTION@@|android.app.action.DEVICE_ADMIN_ENABLED|' "$FIXTURES/manifest"
  else
    sed -i 's|@@ADMIN_ACTION@@|android.app.action.NOT_ADMIN_ENABLED|' "$FIXTURES/manifest"
  fi
  if [[ "$USER_EXPORTED" == true ]]; then
    sed -i 's|@@USER_EXPORTED@@|true|' "$FIXTURES/manifest"
  else
    sed -i 's|@@USER_EXPORTED@@|false|' "$FIXTURES/manifest"
  fi
  if [[ "$USER_PERMISSION" == true ]]; then
    sed -i 's|@@USER_PERMISSION@@|BIND_DEVICE_ADMIN|' "$FIXTURES/manifest"
  else
    sed -i 's|@@USER_PERMISSION@@|NONE|' "$FIXTURES/manifest"
  fi
  if [[ "$USER_METADATA" == true ]]; then
    sed -i 's|@@USER_METADATA@@|android.app.device_admin|' "$FIXTURES/manifest"
  else
    sed -i 's|@@USER_METADATA@@|android.app.not_the_admin_metadata|' "$FIXTURES/manifest"
  fi
  if [[ "$OVERLAY_PERMISSION" == true ]]; then
    sed -i 's|@@OVERLAY_PERMISSION@@|    E: uses-permission (line=40)\n        A: http://schemas.android.com/apk/res/android:name(0x01010003)="android.permission.HIDE_OVERLAY_WINDOWS" (Raw: "android.permission.HIDE_OVERLAY_WINDOWS")|' "$FIXTURES/manifest"
  else
    sed -i 's|@@OVERLAY_PERMISSION@@||' "$FIXTURES/manifest"
  fi
  if [[ "$ALL_FILES_PERMISSION" == true ]]; then
    sed -i 's|@@ALL_FILES_PERMISSION@@|    E: uses-permission (line=41)\\n        A: http://schemas.android.com/apk/res/android:name(0x01010003)="android.permission.MANAGE_EXTERNAL_STORAGE" (Raw: "android.permission.MANAGE_EXTERNAL_STORAGE")|' "$FIXTURES/manifest"
  else
    sed -i 's|@@ALL_FILES_PERMISSION@@||' "$FIXTURES/manifest"
  fi
  if [[ "$TEST_ONLY" == 1 ]]; then
    sed -i 's|@@TEST_ONLY@@|        A: http://schemas.android.com/apk/res/android:testOnly(0x01010279)=true|' "$FIXTURES/manifest"
  else
    sed -i 's|@@TEST_ONLY@@||' "$FIXTURES/manifest"
  fi

  {
    printf "package: name='%s' versionCode='2026120698' versionName='0.25.0'\n" "$PACKAGE_FIXTURE"
    printf "minSdkVersion:'%s'\n" "$MIN_SDK_FIXTURE"
    printf "targetSdkVersion:'%s'\n" "$TARGET_SDK_FIXTURE"
    if [[ "$DEBUGGABLE" == 1 ]]; then
      printf 'application-debuggable\n'
    fi
  } > "$FIXTURES/badging"

  {
    printf 'Signer #1 certificate DN: CN=Phone Diary, O=Jeffers\n'
    printf 'Signer #1 certificate SHA-256 digest: %s\n' "$CERT"
    printf 'Signer #1 certificate SHA-1 digest: 00:11:22:33\n'
  } > "$FIXTURES/certs"
}

# The shape aapt2 dump xmltree emits, trimmed to the elements DPC-01..DPC-09 read.
write_manifest_template() {
  cat > "$WORK/template/manifest.in" <<'TEMPLATE'
N: android=http://schemas.android.com/apk/res/android (line=12)
  E: manifest (line=12)
    A: http://schemas.android.com/apk/res/android:versionCode(0x0101021b)=2026120698
    A: http://schemas.android.com/apk/res/android:versionName(0x0101021c)="0.25.0" (Raw: "0.25.0")
    A: package="@@PACKAGE@@" (Raw: "@@PACKAGE@@")
@@OVERLAY_PERMISSION@@
@@ALL_FILES_PERMISSION@@
      E: uses-sdk (line=17)
        A: http://schemas.android.com/apk/res/android:minSdkVersion(0x0101020c)=@@MIN@@
        A: http://schemas.android.com/apk/res/android:targetSdkVersion(0x01010270)=@@TARGET@@
      E: application (line=115)
        A: http://schemas.android.com/apk/res/android:name(0x01010003)="com.jeffers.phonediary.PhoneDiaryApplication" (Raw: "com.jeffers.phonediary.PhoneDiaryApplication")
        A: http://schemas.android.com/apk/res/android:debuggable(0x0101000f)=false
@@TEST_ONLY@@
          E: activity (line=180)
            A: http://schemas.android.com/apk/res/android:name(0x01010003)="@@PROV_NAME@@" (Raw: "@@PROV_NAME@@")
            A: http://schemas.android.com/apk/res/android:exported(0x01010010)=@@PROV_EXPORTED@@
            A: http://schemas.android.com/apk/res/android:permission(0x01010006)="android.permission.BIND_DEVICE_ADMIN" (Raw: "android.permission.BIND_DEVICE_ADMIN")
              E: intent-filter (line=184)
                  E: action (line=185)
                    A: http://schemas.android.com/apk/res/android:name(0x01010003)="@@PROV_ACTION@@" (Raw: "@@PROV_ACTION@@")
          E: activity (line=190)
            A: http://schemas.android.com/apk/res/android:name(0x01010003)="@@COMP_NAME@@" (Raw: "@@COMP_NAME@@")
            A: http://schemas.android.com/apk/res/android:exported(0x01010010)=@@COMP_EXPORTED@@
            A: http://schemas.android.com/apk/res/android:permission(0x01010006)="android.permission.BIND_DEVICE_ADMIN" (Raw: "android.permission.BIND_DEVICE_ADMIN")
              E: intent-filter (line=194)
                  E: action (line=195)
                    A: http://schemas.android.com/apk/res/android:name(0x01010003)="@@COMP_ACTION@@" (Raw: "@@COMP_ACTION@@")
          E: receiver (line=286)
            A: http://schemas.android.com/apk/res/android:name(0x01010003)="@@ADMIN_NAME@@" (Raw: "@@ADMIN_NAME@@")
            A: http://schemas.android.com/apk/res/android:permission(0x01010006)="android.permission.@@ADMIN_PERMISSION@@" (Raw: "android.permission.@@ADMIN_PERMISSION@@")
            A: http://schemas.android.com/apk/res/android:exported(0x01010010)=@@ADMIN_EXPORTED@@
              E: meta-data (line=290)
                A: http://schemas.android.com/apk/res/android:name(0x01010003)="@@ADMIN_METADATA@@" (Raw: "@@ADMIN_METADATA@@")
                A: http://schemas.android.com/apk/res/android:resource(0x01010025)=@0x7f0d0002
              E: intent-filter (line=291)
                  E: action (line=292)
                    A: http://schemas.android.com/apk/res/android:name(0x01010003)="@@ADMIN_ACTION@@" (Raw: "@@ADMIN_ACTION@@")
          E: receiver (line=298)
            A: http://schemas.android.com/apk/res/android:name(0x01010003)="com.jeffers.phonediary.admin.DeviceOwnerScheduleReceiver" (Raw: "com.jeffers.phonediary.admin.DeviceOwnerScheduleReceiver")
            A: http://schemas.android.com/apk/res/android:exported(0x01010010)=false
          E: receiver (line=306)
            A: http://schemas.android.com/apk/res/android:name(0x01010003)="@@USER_NAME@@" (Raw: "@@USER_NAME@@")
            A: http://schemas.android.com/apk/res/android:permission(0x01010006)="android.permission.@@USER_PERMISSION@@" (Raw: "android.permission.@@USER_PERMISSION@@")
            A: http://schemas.android.com/apk/res/android:exported(0x01010010)=@@USER_EXPORTED@@
              E: meta-data (line=310)
                A: http://schemas.android.com/apk/res/android:name(0x01010003)="@@USER_METADATA@@" (Raw: "@@USER_METADATA@@")
                A: http://schemas.android.com/apk/res/android:resource(0x01010025)=@0x7f0d0003
              E: intent-filter (line=311)
                  E: action (line=312)
                    A: http://schemas.android.com/apk/res/android:name(0x01010003)="android.app.action.DEVICE_ADMIN_ENABLED" (Raw: "android.app.action.DEVICE_ADMIN_ENABLED")
TEMPLATE
}
mkdir -p "$WORK/template"
write_manifest_template

pass=0
failed=0
fail() { echo "FAIL: $*" >&2; failed=$((failed + 1)); }
ok() { echo "ok: $*"; pass=$((pass + 1)); }

run_gate() { # name expected-status expected-output [extra args...]
  local name=$1 expected=$2 pattern=$3
  shift 3
  local out status
  out=$(PD_AAPT2="$STUB/aapt2" PD_APKSIGNER="$STUB/apksigner" PD_DPC_FIXTURES="$FIXTURES" \
        "$GATE" --apk "$APK" "$@" 2>&1)
  status=$?
  if [[ "$status" -ne "$expected" ]]; then
    fail "$name: exit $status, expected $expected"
    printf '%s\n' "$out" | sed 's/^/    /' >&2
    return
  fi
  if ! grep -Fq "$pattern" <<<"$out"; then
    fail "$name: output does not contain '$pattern'"
    printf '%s\n' "$out" | sed 's/^/    /' >&2
    return
  fi
  ok "$name"
}

reset_fixtures; write_fixtures
run_gate "accepts a release-shaped manifest" 0 "DPC manifest: PASS"

reset_fixtures; PACKAGE_FIXTURE="com.jeffers.phonediary.renamed"; write_fixtures
run_gate "rejects a renamed applicationId" 1 "DPC-01 FAIL"

reset_fixtures; TEST_ONLY=1; write_fixtures
run_gate "rejects android:testOnly=true" 1 "DPC-05 FAIL"

reset_fixtures; ADMIN_NAME="com.jeffers.phonediary.admin.PhoneAdmin"; write_fixtures
run_gate "rejects a renamed admin receiver" 1 "DPC-02 FAIL"

reset_fixtures; ADMIN_PERMISSION=false; write_fixtures
run_gate "rejects an admin receiver without BIND_DEVICE_ADMIN" 1 "DPC-02 FAIL"

reset_fixtures; ADMIN_EXPORTED=false; write_fixtures
run_gate "rejects an unexported admin receiver" 1 "DPC-02 FAIL"

reset_fixtures; ADMIN_METADATA=false; write_fixtures
run_gate "rejects an admin receiver without the device_admin metadata" 1 "DPC-02 FAIL"

reset_fixtures; ADMIN_ACTION=false; write_fixtures
run_gate "rejects an admin receiver that ignores DEVICE_ADMIN_ENABLED" 1 "DPC-02 FAIL"

reset_fixtures; USER_NAME="com.jeffers.phonediary.admin.UserAdmin"; write_fixtures
run_gate "rejects a renamed user-space admin receiver" 1 "DPC-09 FAIL"

reset_fixtures; USER_EXPORTED=false; write_fixtures
run_gate "rejects an unexported user-space admin receiver" 1 "DPC-09 FAIL"

reset_fixtures; USER_PERMISSION=false; write_fixtures
run_gate "rejects a user-space admin without BIND_DEVICE_ADMIN" 1 "DPC-09 FAIL"

reset_fixtures; USER_METADATA=false; write_fixtures
run_gate "rejects a user-space admin without the device_admin metadata" 1 "DPC-09 FAIL"

reset_fixtures; PROV_ACTION="android.app.action.NOT_PROVISIONING"; write_fixtures
run_gate "rejects a missing GET_PROVISIONING_MODE handler" 1 "DPC-03 FAIL"

reset_fixtures; PROV_EXPORTED=false; write_fixtures
run_gate "rejects an unexported provisioning handler" 1 "DPC-03 FAIL"

reset_fixtures; COMP_ACTION="android.app.action.NOT_COMPLIANCE"; write_fixtures
run_gate "rejects a missing ADMIN_POLICY_COMPLIANCE handler" 1 "DPC-04 FAIL"

reset_fixtures; COMP_EXPORTED=false; write_fixtures
run_gate "rejects an unexported policy-compliance handler" 1 "DPC-04 FAIL"

reset_fixtures; MIN_SDK_FIXTURE=30; write_fixtures
run_gate "rejects an SDK floor regression" 1 "DPC-06 FAIL"

reset_fixtures; TARGET_SDK_FIXTURE=35; write_fixtures
run_gate "rejects a target SDK regression" 1 "DPC-06 FAIL"

reset_fixtures; CERT=$DEBUG_CERT; write_fixtures
run_gate "rejects a different signer" 1 "DPC-07 FAIL"

reset_fixtures; CERT=""; write_fixtures
run_gate "rejects an unsigned APK" 1 "DPC-07 FAIL"

reset_fixtures; DEBUGGABLE=1; write_fixtures
run_gate "rejects a debuggable release" 1 "DPC-07 FAIL"

# Without the permission the anti-tapjacking call is a silent no-op, which is exactly the
# failure a release gate exists to catch before a phone does.
reset_fixtures; OVERLAY_PERMISSION=false; write_fixtures
run_gate "rejects an APK that cannot hide overlay windows" 1 "DPC-08 FAIL"

# Without the all-files declaration the grant can never be turned on, and the inventory
# silently shrinks to the media collections while consent promises every file.
reset_fixtures; ALL_FILES_PERMISSION=false; write_fixtures
run_gate "rejects an APK with no all-files access" 1 "DPC-10 FAIL"

# CI has no release key: --allow-debug must skip only DPC-07, not the six structural checks.
reset_fixtures; DEBUGGABLE=1; CERT=$DEBUG_CERT; write_fixtures
run_gate "accepts a CI debug build with --allow-debug" 0 "DPC-07 SKIP" --allow-debug

reset_fixtures; DEBUGGABLE=1; CERT=$DEBUG_CERT; TEST_ONLY=1; write_fixtures
run_gate "--allow-debug still rejects testOnly" 1 "DPC-05 FAIL" --allow-debug

reset_fixtures; write_fixtures
run_gate "honours an explicit --expect-signer" 0 "DPC manifest: PASS" --expect-signer "$PINNED"

# An APK that is not there is a usage error, not a pass.
out=$(PD_AAPT2="$STUB/aapt2" PD_APKSIGNER="$STUB/apksigner" PD_DPC_FIXTURES="$FIXTURES" \
      "$GATE" --apk "$WORK/absent.apk" 2>&1)
status=$?
if [[ "$status" -eq 2 ]]; then ok "exits 2 when the APK is missing"; else
  fail "missing APK: exit $status, expected 2"
fi

echo
if [[ "$failed" -gt 0 ]]; then
  echo "DPC manifest gate tests: FAIL — $failed failed, $pass passed" >&2
  exit 1
fi
echo "DPC manifest gate tests: PASS — $pass cases"
