#!/usr/bin/env bash
# DPC manifest gate: the ten facts a Device-Owner-capable Phone Diary APK must carry.
#
# Why this exists: the Device Owner role is what lets the app put a switched-off
# accessibility service back, so a release whose admin receiver or Android 12+
# provisioning handlers have been renamed, disabled by a manifest-merge mistake, or
# shipped with `android:testOnly="true"` is not a weaker build — it is a build that
# cannot provision a family phone at all, and `INSTALL_FAILED_TEST_ONLY` stops it
# installing anywhere else either.
#
# It reads the *compiled* manifest with aapt2, not the source tree: the mistakes this
# gate exists for (manifest merger choices, build-type flags, a stale APK) are invisible
# in source and obvious in bytes.
#
#   tools/verify-dpc-manifest.sh [--apk PATH] [--allow-debug] [--expect-signer SHA256]
#
# Without --apk it reads the newest release APK under android/app/build/outputs/apk/
# release/. Without --allow-debug it demands the pinned release certificate and a
# non-debuggable manifest — the checks that make it a *release* gate.
#
# --allow-debug exists for CI, which has no release key and builds a debug APK. It skips
# DPC-07 (signing) and still enforces the other six: package identity, the admin receiver,
# both provisioning handlers, SDK levels, and the testOnly rejection. The release pipeline
# (tools/build-release.sh) calls this script with no flags, so the signer pin is enforced
# on the artifact that can actually reach a phone.
#
# Tools come from the SDK the build used; PD_AAPT2 / PD_APKSIGNER override them (used by
# tools/test-verify-dpc-manifest.sh, which drives this whole script through stub tools).
set -uo pipefail

# The app signing key recorded in docs/08-release-engineering.md §20.4a.
# tools/build-release.sh compares the APK against the keystore actually used; this
# constant compares it against the published identity. Both must agree. The value is
# read out of tools/signing-allowlist.json rather than written again here, so the pin
# has one source; tools/check-signing-allowlist.py proves the two agree.
PINNED_SIGNER_SHA256=$(python3 - "$(cd "$(dirname "$0")" && pwd)/signing-allowlist.json" <<'PY'
import json, sys
print(json.load(open(sys.argv[1], encoding="utf-8"))["packages"]["com.jeffers.phonediary"])
PY
)
PACKAGE=com.jeffers.phonediary
ADMIN_RECEIVER=$PACKAGE.admin.PhoneDiaryAdmin
USER_ADMIN_RECEIVER=$PACKAGE.admin.UserSpaceAdmin
PROVISIONING_ACTIVITY=$PACKAGE.admin.GetProvisioningModeActivity
COMPLIANCE_ACTIVITY=$PACKAGE.admin.PolicyComplianceActivity
MIN_SDK=33
TARGET_SDK=36

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/.." && pwd)

usage() {
  cat >&2 <<'USAGE'
usage: tools/verify-dpc-manifest.sh [--apk PATH] [--allow-debug] [--expect-signer SHA256]

  --apk PATH               APK to inspect (default: newest release APK under
                           android/app/build/outputs/apk/release/, or $PD_APK)
  --allow-debug            CI mode: skip the signing/not-debuggable check (DPC-07)
  --expect-signer SHA256   pinned certificate digest (default: the published key)

Ten checks, DPC-01..DPC-10: package identity, admin receiver continuity, both Android
12+ provisioning handlers, android:testOnly absent, SDK levels, release signing, the
HIDE_OVERLAY_WINDOWS permission the anti-tapjacking defence needs, the ordinary-install
admin receiver that makes Android ask before the app is removed or switched off, and the
all-files access the file inventory is granted. --allow-debug skips only DPC-07.
USAGE
}

APK=""
ALLOW_DEBUG=0
EXPECTED_SIGNER=$PINNED_SIGNER_SHA256
while (( $# )); do
  case "$1" in
    --apk) APK=${2:-}; shift 2 || { echo "error: --apk needs a path" >&2; exit 2; } ;;
    --apk=*) APK=${1#--apk=}; shift ;;
    --allow-debug) ALLOW_DEBUG=1; shift ;;
    --expect-signer) EXPECTED_SIGNER=${2:-}; shift 2 || { echo "error: --expect-signer needs a digest" >&2; exit 2; } ;;
    --expect-signer=*) EXPECTED_SIGNER=${1#--expect-signer=}; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "error: unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
done

if [[ -z "$APK" ]]; then
  if [[ -n "${PD_APK:-}" ]]; then
    APK=$PD_APK
  else
    APK=$(ls -t "$ROOT"/android/app/build/outputs/apk/release/*.apk 2>/dev/null | head -1)
  fi
fi
if [[ -z "$APK" || ! -f "$APK" ]]; then
  echo "error: no APK to verify." >&2
  echo "  pass --apk PATH, set PD_APK, or build one with tools/build-release.sh." >&2
  exit 2
fi

SDK=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}
BUILD_TOOLS=$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1)
AAPT2=${PD_AAPT2:-${BUILD_TOOLS:+$BUILD_TOOLS/aapt2}}
APKSIGNER=${PD_APKSIGNER:-${BUILD_TOOLS:+$BUILD_TOOLS/apksigner}}
if [[ ! -x "$AAPT2" ]]; then
  echo "error: no aapt2 at ${AAPT2:-<unset>}; set ANDROID_HOME or PD_AAPT2." >&2
  exit 2
fi
if [[ "$ALLOW_DEBUG" -eq 0 && ! -x "$APKSIGNER" ]]; then
  echo "error: no apksigner at ${APKSIGNER:-<unset>}; set ANDROID_HOME or PD_APKSIGNER." >&2
  exit 2
fi

BADGING=$("$AAPT2" dump badging "$APK" 2>/dev/null)
TREE=$("$AAPT2" dump xmltree --file AndroidManifest.xml "$APK" 2>/dev/null)
if [[ -z "$BADGING" || -z "$TREE" ]]; then
  echo "error: $APK has no readable manifest (is it an APK?)." >&2
  exit 2
fi

failures=0
skipped=0
report() { # id verdict detail
  printf 'DPC-%s %-4s %s\n' "$1" "$2" "$3"
  if [[ "$2" == FAIL ]]; then failures=$((failures + 1)); fi
  if [[ "$2" == SKIP ]]; then skipped=$((skipped + 1)); fi
}

# The compiled element block for one component, selected by its exact class name, so a
# renamed receiver is a missing block rather than a grep that still matches something.
component_block() { # element wanted-name
  awk -v element="$1" -v wanted="\"$2\"" '
    function indent(line,   n) { n = 0; while (substr(line, n + 1, 1) == " ") n++; return n }
    {
      line = $0
      if (line ~ ("^ *E: " element " \\(")) {
        if (block != "" && index(block, wanted)) { print block; block = "" }
        block = line ORS
        start = indent(line)
        next
      }
      if (block != "") {
        if (indent(line) <= start) {
          if (index(block, wanted)) { print block }
          block = ""
        } else {
          block = block line ORS
        }
      }
    }
    END { if (block != "" && index(block, wanted)) print block }' <<<"$TREE"
}

has_attr_true() { grep -Eq ":$1\(0x[0-9a-f]+\)=true" <<<"$2"; }

# DPC-01 package identity. A renamed applicationId silently forks the app: no update,
# and the F-Droid metadata points at a package that no longer exists.
if grep -Fq "package: name='$PACKAGE'" <<<"$BADGING"; then
  report 01 PASS "$PACKAGE"
else
  got=$(sed -n "s/^package: name='\([^']*\)'.*/\1/p" <<<"$BADGING" | head -1)
  report 01 FAIL "package is '${got:-unreadable}', expected $PACKAGE"
fi

# DPC-02 admin receiver continuity. §01-V7-MERGE-GUARDRAILS.md says never rename it: the
# component name is stored in the system's device-admin list, so a rename during an
# update orphans the Device Owner, and without BIND_DEVICE_ADMIN the system refuses to
# bind the receiver at all.
admin=$(component_block receiver "$ADMIN_RECEIVER")
if [[ -z "$admin" ]]; then
  report 02 FAIL "no receiver $ADMIN_RECEIVER (renamed by a manifest merge?)"
elif ! has_attr_true exported "$admin"; then
  report 02 FAIL "$ADMIN_RECEIVER is not exported"
elif ! grep -Fq 'BIND_DEVICE_ADMIN' <<<"$admin"; then
  report 02 FAIL "$ADMIN_RECEIVER lacks android.permission.BIND_DEVICE_ADMIN"
elif ! grep -Fq '"android.app.device_admin"' <<<"$admin"; then
  report 02 FAIL "$ADMIN_RECEIVER lacks the android.app.device_admin metadata"
elif ! grep -Fq '"android.app.action.DEVICE_ADMIN_ENABLED"' <<<"$admin"; then
  report 02 FAIL "$ADMIN_RECEIVER does not answer DEVICE_ADMIN_ENABLED"
else
  report 02 PASS "$ADMIN_RECEIVER exported under BIND_DEVICE_ADMIN"
fi

# DPC-03/DPC-04 the Android 12+ provisioning entry points. A Device Owner is provisioned
# by the system sending GET_PROVISIONING_MODE and then ADMIN_POLICY_COMPLIANCE; a missing
# or unexported handler shows up as a provisioning flow that stops on a blank screen.
provisioning=$(component_block activity "$PROVISIONING_ACTIVITY")
if [[ -z "$provisioning" ]]; then
  report 03 FAIL "no activity $PROVISIONING_ACTIVITY"
elif ! has_attr_true exported "$provisioning"; then
  report 03 FAIL "$PROVISIONING_ACTIVITY is not exported"
elif ! grep -Fq 'BIND_DEVICE_ADMIN' <<<"$provisioning"; then
  report 03 FAIL "$PROVISIONING_ACTIVITY lacks android.permission.BIND_DEVICE_ADMIN"
elif ! grep -Fq '"android.app.action.GET_PROVISIONING_MODE"' <<<"$provisioning"; then
  report 03 FAIL "$PROVISIONING_ACTIVITY does not answer GET_PROVISIONING_MODE"
else
  report 03 PASS "$PROVISIONING_ACTIVITY exported under BIND_DEVICE_ADMIN"
fi

compliance=$(component_block activity "$COMPLIANCE_ACTIVITY")
if [[ -z "$compliance" ]]; then
  report 04 FAIL "no activity $COMPLIANCE_ACTIVITY"
elif ! has_attr_true exported "$compliance"; then
  report 04 FAIL "$COMPLIANCE_ACTIVITY is not exported"
elif ! grep -Fq 'BIND_DEVICE_ADMIN' <<<"$compliance"; then
  report 04 FAIL "$COMPLIANCE_ACTIVITY lacks android.permission.BIND_DEVICE_ADMIN"
elif ! grep -Fq '"android.app.action.ADMIN_POLICY_COMPLIANCE"' <<<"$compliance"; then
  report 04 FAIL "$COMPLIANCE_ACTIVITY does not answer ADMIN_POLICY_COMPLIANCE"
else
  report 04 PASS "$COMPLIANCE_ACTIVITY exported under BIND_DEVICE_ADMIN"
fi

# DPC-05 the card's headline. `android:testOnly="true"` makes the installer refuse the
# APK with INSTALL_FAILED_TEST_ONLY on any phone that did not pass `adb install -t`, and
# a test-only build is not a release. It is checked in every mode, debug included: a
# debug build carries debuggable=true but must never carry testOnly.
if grep -Eq ':testOnly\(0x[0-9a-f]+\)=true' <<<"$TREE"; then
  report 05 FAIL 'android:testOnly="true" — this APK cannot install as a release'
else
  report 05 PASS 'android:testOnly is absent or false'
fi

# DPC-06 SDK levels. minSdk is a promise about the oldest phone and targetSdk a promise
# about the platform behaviour the code was reviewed under; both moved in the same
# manifest as the components above, so a regression here is a different product.
#
# 33 is the floor the product actually supports (R12-SC-08): every control the audit trail
# asks for — the v3 signing scheme the updater reads, the notification-listener and
# accessibility behaviour, the per-app language configuration — is a 33 platform feature,
# and a build that claimed 31 while every one of those checks was written against 33 would
# be advertising support it never tested.
min=$(sed -n "s/^minSdkVersion:'\([0-9]*\)'.*/\1/p" <<<"$BADGING" | head -1)
[[ -n "$min" ]] || min=$(sed -n "s/^sdkVersion:'\([0-9]*\)'.*/\1/p" <<<"$BADGING" | head -1)
target=$(sed -n "s/^targetSdkVersion:'\([0-9]*\)'.*/\1/p" <<<"$BADGING" | head -1)
if [[ "$min" == "$MIN_SDK" && "$target" == "$TARGET_SDK" ]]; then
  report 06 PASS "minSdk $min, targetSdk $target"
else
  report 06 FAIL "minSdk ${min:-unreadable}/targetSdk ${target:-unreadable}, expected $MIN_SDK/$TARGET_SDK"
fi

# DPC-07 release authentication: the published certificate and no debug flag. The
# certificate pin is what stops a well-formed APK signed by a different key from being
# called a release; `application-debuggable` is the other half of "this is not a test
# build" and was how 0.2.0 shipped.
if [[ "$ALLOW_DEBUG" -eq 1 ]]; then
  report 07 SKIP "--allow-debug: signing and debuggable are the release pipeline's check"
else
  certs=$("$APKSIGNER" verify --print-certs "$APK" 2>/dev/null)
  signers=$(sed -n 's/.*certificate SHA-256 digest: //p' <<<"$certs" | tr -d ':' | tr 'A-F' 'a-f' | sort -u)
  signer_count=$(grep -c . <<<"$signers")
  if [[ -z "$certs" ]]; then
    report 07 FAIL "the APK does not verify (unsigned or tampered)"
  elif grep -Fq 'application-debuggable' <<<"$BADGING"; then
    report 07 FAIL "the APK is debuggable; a release must not be"
  elif [[ "$signer_count" -ne 1 ]]; then
    report 07 FAIL "expected one signer, found $signer_count"
  elif [[ "$signers" != "$EXPECTED_SIGNER" ]]; then
    report 07 FAIL "signer $signers is not the pinned $EXPECTED_SIGNER"
  else
    report 07 PASS "signed by $EXPECTED_SIGNER and not debuggable"
  fi
fi

# DPC-08 the overlay defence. SecureWindow calls Window.setHideOverlayWindows(true) on the
# block screen and both provisioning screens; without this normal permission the call is a
# no-op, and a tap-stealing overlay can sit over a break-glass code field or a consent
# button while every source-level check still passes.
if grep -Fq 'android.permission.HIDE_OVERLAY_WINDOWS' <<<"$TREE"; then
  report 08 PASS 'HIDE_OVERLAY_WINDOWS is declared'
else
  report 08 FAIL 'HIDE_OVERLAY_WINDOWS is missing; setHideOverlayWindows() would silently do nothing'
fi

# DPC-09 the ordinary-install admin. On a phone that is not a Device Owner this receiver is
# the only reason Android asks before the app is removed or switched off (v7 W08-01), and its
# absence is silent: the Kotlin compiles, the offer screen simply never produces an admin.
# It carries no policies, so this check asserts the wiring — exported, bound to the system
# permission, and pointing at a device_admin resource — not any capability.
user_admin=$(component_block receiver "$USER_ADMIN_RECEIVER")
if [[ -z "$user_admin" ]]; then
  report 09 FAIL "no receiver $USER_ADMIN_RECEIVER (renamed by a manifest merge?)"
elif ! has_attr_true exported "$user_admin"; then
  report 09 FAIL "$USER_ADMIN_RECEIVER is not exported"
elif ! grep -Fq 'BIND_DEVICE_ADMIN' <<<"$user_admin"; then
  report 09 FAIL "$USER_ADMIN_RECEIVER lacks android.permission.BIND_DEVICE_ADMIN"
elif ! grep -Fq '"android.app.device_admin"' <<<"$user_admin"; then
  report 09 FAIL "$USER_ADMIN_RECEIVER lacks the android.app.device_admin metadata"
else
  report 09 PASS "$USER_ADMIN_RECEIVER exported under BIND_DEVICE_ADMIN"
fi

# DPC-10 the all-files access. The file inventory reads shared storage, Downloads and
# Documents through MANAGE_EXTERNAL_STORAGE; without the declaration the grant can never be
# turned on in Settings, and the inventory silently falls back to the media collections
# while the consent screen promises every file. A declaration is not a grant -- the child
# still enables it -- so this asserts only that it is there to be granted.
if grep -Fq 'android.permission.MANAGE_EXTERNAL_STORAGE' <<<"$TREE"; then
  report 10 PASS 'MANAGE_EXTERNAL_STORAGE is declared'
else
  report 10 FAIL 'MANAGE_EXTERNAL_STORAGE is missing; the all-files grant could never be enabled'
fi

total=10
if [[ "$failures" -gt 0 ]]; then
  echo "DPC manifest: FAIL — $failures of $total checks failed for $APK" >&2
  exit 1
fi
echo "DPC manifest: PASS — $total checks for $APK (${skipped} skipped)"
