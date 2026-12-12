#!/usr/bin/env bash
# The 10-second USB hardware-in-the-loop bench: seven probes, one `adb shell` call.
#
# What this is for. Every Device Owner claim in this repository that needs a phone — the
# owner is this app, the owner is affiliated, the app cannot be uninstalled, the core
# restriction is set, Private DNS is strict, the OEM's own dialer and keyboard were not
# swept up, both AppOps are granted, the notification listener is bound, the battery
# exemption is in place — is asserted somewhere by a source contract and nowhere by a
# handset. This script reads all of them at once and prints a table, so accepting a build
# on a phone is one command instead of a checklist read by eye.
#
# Why one call. The first version of this kind of harness runs `adb shell` fifteen times:
# each call is a serial round trip (~60-200 ms over USB, seconds over wireless adb), and a
# phone that drops off mid-run leaves half a matrix. Here a single shell session echoes each
# probe's marker and output, and the parser downstream turns it into rows. The elapsed time
# of that one read is measured and printed against the 10-second budget, because "10-second
# bench" is a claim, not a description.
#
# What it does not do. It never mutates the phone: no `dpm`, no `pm`, no settings writes, no
# installs. It is safe to run on the child's actual handset, and it is the only way to get
# the matrix on an OEM image nobody has tested before.
#
#   tools/test-device-owner-hil.sh                      # the attached phone, auto tier
#   tools/test-device-owner-hil.sh --serial 192.168.1.48:35849
#   tools/test-device-owner-hil.sh --tier ordinary      # the §24.4 ordinary install
#   tools/test-device-owner-hil.sh --allow-debug        # cycling a worktree build
#   tools/test-device-owner-hil.sh --capture /tmp/hil   # keep the raw capture as a fixture
#   tools/test-device-owner-hil.sh --from-capture /tmp/hil/capture.txt
#
# The parser (`tools/hil/hil_probe.py`) decides every verdict, so the rules can be tested
# without a phone (`python3 tools/test_hil_bench.py`, fixtures in tools/fixtures/hil/).
# `PD_HIL_ADB` replaces adb with a stub: that is how the whole script is exercised in CI.
#
# Exit: 0 every check passed (warnings allowed), 1 a check failed, 2 the bench could not
# run (no device, no adb, bad arguments), 3 nothing failed but a fact could not be read.
set -uo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/.." && pwd)
PACKAGE=com.jeffers.phonediary

BUDGET_MS=${PD_HIL_BUDGET_MS:-10000}
SERIAL=${PD_HIL_SERIAL:-${ANDROID_SERIAL:-}}
TIER=auto
ALLOW_DEBUG=0
FROM_CAPTURE=
CAPTURE_DIR=
JSON_OUT=
MARKDOWN_OUT=
VERBOSE=0
PRINT_PROBE_SCRIPT=0
EXPECT_RESTRICTION=()
EXPECT_PRIVATE_DNS=
EXPECT_AFFILIATION=
EXPECT_NO_UNINSTALL_BLOCK=0

usage() {
  cat <<'USAGE'
usage: tools/test-device-owner-hil.sh [options]

  --serial SERIAL          adb serial (default: $PD_HIL_SERIAL, $ANDROID_SERIAL, or the
                           one attached device)
  --tier auto|device-owner|ordinary
                           expectations to hold this phone to (default: auto — owner
                           present means device-owner)
  --allow-debug            this is a debug build being cycled, not a release: HIL-03 is
                           skipped instead of failed
  --expect-restriction NAME
                           also require this DPM user restriction (repeatable); only
                           no_config_date_time is required on its own
  --expect-private-dns HOST
                           fail when Private DNS is not strict on this hostname
  --expect-affiliation ID  fail when the owner's affiliation ids do not contain it
  --expect-no-uninstall-block
                           the owner should NOT block uninstall (a disposable bench phone)
  --from-capture PATH      replay a saved capture; no device is touched
  --capture DIR            keep the raw capture, the Markdown report and the facts JSON
  --json PATH              also write the facts and verdicts as JSON
  --markdown PATH          also write the Markdown report
  --budget-ms N            override the 10-second read budget (default: $PD_HIL_BUDGET_MS)
  --verbose                show the adb command and its stderr
  --print-probe-script     print the script the device runs and exit (for the tests)
  -h, --help               this text

Exit codes: 0 pass, 1 fail, 2 cannot run, 3 nothing failed but something could not be read.
USAGE
}

while (( $# )); do
  case "$1" in
    --serial) SERIAL=${2:-}; shift 2 || { echo "error: --serial needs a value" >&2; exit 2; } ;;
    --serial=*) SERIAL=${1#--serial=}; shift ;;
    --tier) TIER=${2:-}; shift 2 || { echo "error: --tier needs a value" >&2; exit 2; } ;;
    --tier=*) TIER=${1#--tier=}; shift ;;
    --allow-debug) ALLOW_DEBUG=1; shift ;;
    --expect-restriction) EXPECT_RESTRICTION+=("${2:-}"); shift 2 || { echo "error: --expect-restriction needs a value" >&2; exit 2; } ;;
    --expect-restriction=*) EXPECT_RESTRICTION+=("${1#--expect-restriction=}"); shift ;;
    --expect-private-dns) EXPECT_PRIVATE_DNS=${2:-}; shift 2 || { echo "error: --expect-private-dns needs a host" >&2; exit 2; } ;;
    --expect-private-dns=*) EXPECT_PRIVATE_DNS=${1#--expect-private-dns=}; shift ;;
    --expect-affiliation) EXPECT_AFFILIATION=${2:-}; shift 2 || { echo "error: --expect-affiliation needs an id" >&2; exit 2; } ;;
    --expect-affiliation=*) EXPECT_AFFILIATION=${1#--expect-affiliation=}; shift ;;
    --expect-no-uninstall-block) EXPECT_NO_UNINSTALL_BLOCK=1; shift ;;
    --from-capture) FROM_CAPTURE=${2:-}; shift 2 || { echo "error: --from-capture needs a path" >&2; exit 2; } ;;
    --from-capture=*) FROM_CAPTURE=${1#--from-capture=}; shift ;;
    --capture) CAPTURE_DIR=${2:-}; shift 2 || { echo "error: --capture needs a directory" >&2; exit 2; } ;;
    --capture=*) CAPTURE_DIR=${1#--capture=}; shift ;;
    --json) JSON_OUT=${2:-}; shift 2 || { echo "error: --json needs a path" >&2; exit 2; } ;;
    --json=*) JSON_OUT=${1#--json=}; shift ;;
    --markdown) MARKDOWN_OUT=${2:-}; shift 2 || { echo "error: --markdown needs a path" >&2; exit 2; } ;;
    --markdown=*) MARKDOWN_OUT=${1#--markdown=}; shift ;;
    --budget-ms) BUDGET_MS=${2:-}; shift 2 || { echo "error: --budget-ms needs a number" >&2; exit 2; } ;;
    --budget-ms=*) BUDGET_MS=${1#--budget-ms=}; shift ;;
    --verbose) VERBOSE=1; shift ;;
    --print-probe-script) PRINT_PROBE_SCRIPT=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "error: unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
done

case "$TIER" in
  auto|device-owner|ordinary) ;;
  *) echo "error: --tier must be auto, device-owner or ordinary" >&2; exit 2 ;;
esac
if ! [[ "$BUDGET_MS" =~ ^[0-9]+$ ]]; then
  echo "error: --budget-ms must be a number of milliseconds" >&2
  exit 2
fi

# ---- the seven probes --------------------------------------------------------------
#
# One shell session on the device. Each `echo '@@ PD-HIL <probe> @@'` opens a section; the
# parser splits on those markers. Everything here is a read: `getprop`, `dumpsys`, `appops
# get`, `settings get`, `am get-standby-bucket`. `2>/dev/null` on each command keeps a
# service this image does not have from filling the capture with noise — a missing service
# is an empty section, and an empty section is UNKNOWN rather than a pass.
read -r -d '' PROBE_SCRIPT <<'PD_HIL' || true
echo '@@ PD-HIL identity @@'
echo "manufacturer=$(getprop ro.product.manufacturer)"
echo "brand=$(getprop ro.product.brand)"
echo "model=$(getprop ro.product.model)"
echo "device=$(getprop ro.product.device)"
echo "sdk=$(getprop ro.build.version.sdk)"
echo "release=$(getprop ro.build.version.release)"
echo "fingerprint=$(getprop ro.build.fingerprint)"
echo "build_type=$(getprop ro.build.type)"
echo "build_tags=$(getprop ro.build.tags)"
pkg=$(dumpsys package com.jeffers.phonediary 2>/dev/null)
echo "version_name=$(printf '%s\n' "$pkg" | sed -n 's/.*versionName=\([^ ]*\).*/\1/p' | head -1)"
echo "version_code=$(printf '%s\n' "$pkg" | sed -n 's/.*versionCode=\([0-9]*\).*/\1/p' | head -1)"
echo "target_sdk=$(printf '%s\n' "$pkg" | sed -n 's/.*targetSdk=\([0-9]*\).*/\1/p' | head -1)"
echo "package_flags=$(printf '%s\n' "$pkg" | grep -m1 'flags=\[' | sed 's/.*flags=\[//; s/\].*//')"
echo "package_user_state=$(printf '%s\n' "$pkg" | grep -m1 'User 0:' | sed 's/^ *//')"
echo '@@ PD-HIL device_policy @@'
echo 'owners:'
dpm list-owners 2>/dev/null
echo 'admins:'
dumpsys deviceadmin 2>/dev/null | head -40
echo 'policy:'
dumpsys device_policy 2>/dev/null | head -600
dumpsys device_policy 2>/dev/null | grep -iE 'uninstall|user.?control|affiliation|no_[a-z_]{3,}' | head -60
echo '@@ PD-HIL connectivity @@'
echo "private_dns_mode=$(settings get global private_dns_mode 2>/dev/null)"
echo "private_dns_specifier=$(settings get global private_dns_specifier 2>/dev/null)"
echo '@@ PD-HIL packages @@'
dumpsys package 2>/dev/null | grep -E '^ *Package \[|User 0:' | head -4000
echo '@@ PD-HIL appops @@'
echo "usage_stats=$(appops get com.jeffers.phonediary GET_USAGE_STATS 2>/dev/null | sed -n 's/.*: \([a-z][a-z]*\).*/\1/p' | head -1)"
echo "restricted_settings=$(appops get com.jeffers.phonediary ACCESS_RESTRICTED_SETTINGS 2>/dev/null | sed -n 's/.*: \([a-z][a-z]*\).*/\1/p' | head -1)"
echo '@@ PD-HIL listeners @@'
echo "enabled=$(settings get secure enabled_notification_listeners 2>/dev/null)"
echo '@@ PD-HIL jobscheduler @@'
echo "whitelist_hits=$(dumpsys deviceidle whitelist 2>/dev/null | grep -c com.jeffers.phonediary)"
echo "standby_bucket=$(am get-standby-bucket com.jeffers.phonediary 2>/dev/null | head -1)"
PD_HIL

# The script above is the shell's only untested surface, so it is printable: the offline
# suite runs it against stub `getprop`/`dumpsys`/`appops`/`settings`/`am` and checks that
# what comes out is what the parser reads. Without that, a typo in one `sed` expression is
# invisible until a phone is attached.
if [[ "$PRINT_PROBE_SCRIPT" -eq 1 ]]; then
  printf '%s\n' "$PROBE_SCRIPT"
  exit 0
fi

# ---- read the phone ---------------------------------------------------------------

now_ms() { python3 -c 'import time; print(int(time.time() * 1000))'; }

capture_file=$(mktemp "${TMPDIR:-/tmp}/pd-hil-capture-XXXXXX.txt")
trap 'rm -f "$capture_file"' EXIT

read_ms=""
if [[ -n "$FROM_CAPTURE" ]]; then
  if [[ ! -f "$FROM_CAPTURE" ]]; then
    echo "error: no capture at $FROM_CAPTURE" >&2
    exit 2
  fi
  cp "$FROM_CAPTURE" "$capture_file"
  # No serial is invented here: the capture's own meta block carries the one the phone was
  # read on, and the report shows that rather than "replayed" in the serial column.
  read_ms=""
else
  ADB=${PD_HIL_ADB:-}
  if [[ -z "$ADB" ]]; then
    for candidate in "${ANDROID_HOME:-}/platform-tools/adb" "${ANDROID_SDK_ROOT:-}/platform-tools/adb" \
      "$HOME/Android/Sdk/platform-tools/adb"; do
      if [[ -x "$candidate" ]]; then ADB=$candidate; break; fi
    done
  fi
  if [[ -z "$ADB" ]]; then
    ADB=$(command -v adb 2>/dev/null || true)
  fi
  if [[ -z "$ADB" ]]; then
    echo "error: no adb. Set ANDROID_HOME, put platform-tools on PATH, or set PD_HIL_ADB." >&2
    exit 2
  fi

  if [[ -z "$SERIAL" ]]; then
    # Refusing beats guessing: with two phones attached, "the first one" is how a bench
    # reports a pass for the wrong handset.
    attached=$("$ADB" devices 2>/dev/null | awk 'NR > 1 && $2 == "device" { print $1 }')
    count=$(printf '%s\n' "$attached" | grep -c . || true)
    if [[ "$count" -eq 0 ]]; then
      echo "error: no device attached. Attach a handset with USB debugging, or pass --serial." >&2
      "$ADB" devices -l >&2 2>/dev/null
      exit 2
    fi
    if [[ "$count" -gt 1 ]]; then
      echo "error: $count devices attached; pass --serial (one of: $(printf '%s' "$attached" | tr '\n' ' '))" >&2
      exit 2
    fi
    SERIAL=$attached
  fi

  if [[ "$VERBOSE" -eq 1 ]]; then
    echo "reading $SERIAL with $ADB" >&2
  fi
  started=$(now_ms)
  # The single round trip this bench exists for. stderr is kept out of the capture: a
  # "device offline" notice must not land inside a probe section and be parsed as a fact.
  if ! "$ADB" -s "$SERIAL" shell "$PROBE_SCRIPT" >"$capture_file" 2>/tmp/pd-hil-adb.$$.err; then
    echo "warning: adb shell reported an error; the capture may be incomplete:" >&2
    sed 's/^/  /' /tmp/pd-hil-adb.$$.err >&2
  elif [[ "$VERBOSE" -eq 1 && -s /tmp/pd-hil-adb.$$.err ]]; then
    sed 's/^/  adb: /' /tmp/pd-hil-adb.$$.err >&2
  fi
  rm -f /tmp/pd-hil-adb.$$.err
  finished=$(now_ms)
  read_ms=$((finished - started))
fi

if [[ ! -s "$capture_file" ]]; then
  echo "as it happens: the capture is empty — nothing was read, so nothing can pass." >&2
fi

# The bench's own bookkeeping rides in the capture so a saved capture replays with the
# timing it was taken at; HIL-14 is then measured on the phone that produced it, not on
# whatever machine is reading the file back. A replay already has its meta block, and a
# second one would make the timing depend on line order.
if [[ -z "$FROM_CAPTURE" ]]; then
  {
    echo '@@ PD-HIL meta @@'
    echo "serial=${SERIAL:-unknown}"
    echo "read_ms=${read_ms:-}"
    echo "captured_at=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    cat "$capture_file"
  } >"$capture_file.with-meta" && mv "$capture_file.with-meta" "$capture_file"
fi

# ---- decide ------------------------------------------------------------------------

parser_args=(--capture "$capture_file" --tier "$TIER" --budget-ms "$BUDGET_MS")
if [[ -n "$SERIAL" ]]; then parser_args+=(--serial "$SERIAL"); fi
if [[ -n "$read_ms" ]]; then parser_args+=(--read-ms "$read_ms"); fi
if [[ "$ALLOW_DEBUG" -eq 1 ]]; then parser_args+=(--allow-debug); fi
if [[ "$EXPECT_NO_UNINSTALL_BLOCK" -eq 1 ]]; then parser_args+=(--expect-no-uninstall-block); fi
if [[ -n "$EXPECT_PRIVATE_DNS" ]]; then parser_args+=(--expect-private-dns "$EXPECT_PRIVATE_DNS"); fi
if [[ -n "$EXPECT_AFFILIATION" ]]; then parser_args+=(--expect-affiliation "$EXPECT_AFFILIATION"); fi
for restriction in ${EXPECT_RESTRICTION[@]+"${EXPECT_RESTRICTION[@]}"}; do
  parser_args+=(--expect-restriction "$restriction")
done

if [[ -n "$CAPTURE_DIR" ]]; then
  mkdir -p "$CAPTURE_DIR"
  JSON_OUT=${JSON_OUT:-$CAPTURE_DIR/facts.json}
  MARKDOWN_OUT=${MARKDOWN_OUT:-$CAPTURE_DIR/report.md}
fi
if [[ -n "$JSON_OUT" ]]; then parser_args+=(--json "$JSON_OUT"); fi
if [[ -n "$MARKDOWN_OUT" ]]; then parser_args+=(--markdown "$MARKDOWN_OUT"); fi

python3 "$ROOT/tools/hil/hil_probe.py" "${parser_args[@]}"
status=$?

if [[ -n "$CAPTURE_DIR" ]]; then
  cp "$capture_file" "$CAPTURE_DIR/capture.txt"
  echo
  echo "capture kept: $CAPTURE_DIR/capture.txt (raw), $CAPTURE_DIR/report.md, $CAPTURE_DIR/facts.json" >&2
  echo "replay it any time with: tools/test-device-owner-hil.sh --from-capture $CAPTURE_DIR/capture.txt" >&2
fi

exit "$status"
