#!/usr/bin/env bash
# Does a published limit actually stop the app on the phone?
#
# Publishes a 60-second daily budget for the browser, waits for the phone to adopt the
# revision, spends the budget, then proves three things in order:
#
#   1. the guard blocks (BlockActivity is the resumed activity, not just a log line),
#   2. the block screen says something a child can act on,
#   3. LIMIT_REACHED lands in the diary on a later sync.
#
# Written in bash throughout: an earlier version ran in zsh and died on "Too many
# arguments" inside a loop, which looks like a product failure and is not one.
#
# Timing is polled, never assumed. The first version slept 8 seconds after reopening the
# browser and then asserted on the database — but the guard evaluates on the *next*
# foreground, and the event only reaches the server on a sync, so a working limit was
# reported as broken while the phone was in fact showing the block screen.
set -uo pipefail

# These scripts publish to the one seeded device. Two of them at once (a gate run and a
# limit run, say) each read current_revision, publish, and then assert their own
# expectation about a counter the other one just moved — which fails as though publishing
# were broken. Serialise instead of guessing.
if command -v flock >/dev/null 2>&1; then
  exec 9>"${TMPDIR:-/tmp}/phone-diary-device-tests.lock"
  flock 9
fi

# Location-independent: the checkout's path and the database container's name are both
# environment details. Hardcoding them meant these tests only ran on one machine — CI
# failed on the very first run with "No such file or directory" from a `cd`.
ROOT=${ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}
DB_CONTAINER=${DB_CONTAINER:-$(docker ps --filter "name=supabase_db_" --format '{{.Names}}' | head -1)}
if [ -z "${DB_CONTAINER:-}" ]; then
  echo "error: no supabase_db_* container is running; start the stack with: supabase start" >&2
  exit 1
fi

# Whatever serial is named is the phone this script drives. ANDROID_SERIAL is honoured
# so `adb` conventions work, and the Waydroid image is only the fallback.
D=${D:-${ANDROID_SERIAL:-192.168.240.112:5555}}
export PATH=$HOME/Android/Sdk/platform-tools:$PATH
cd "$ROOT"

P() { docker exec "$DB_CONTAINER" psql -U postgres -tAc "$1" | tr -d '[:space:]'; }
# Same query without the whitespace squeeze: ids and counts want stripping, a model
# name does not — "Pixel7a" in a refusal message reads like a different phone.
Praw() { docker exec "$DB_CONTAINER" psql -U postgres -tAc "$1" | tr -d '\r' | sed 's/[[:space:]]*$//'; }
say() { printf '%s %s\n' "$(date +%H:%M:%S)" "$1"; }
pass() { printf '  PASS  %s\n' "$1"; }
bad() { printf '  FAIL  %s\n' "$1"; fail=1; }
fail=0

adb -s "$D" get-state >/dev/null 2>&1 || { say "device $D not reachable via adb"; exit 1; }

# The device id changes on every `db reset`, so a hard-coded one rots silently and the
# script "passes" by measuring nothing. Ask the database which phone is live — and match
# it to the phone actually connected: "newest active row" is wrong as soon as a second
# phone has ever been paired, and a budget published to the wrong row is a test that
# reports PASS while nothing on this handset changed.
MODEL=$(adb -s "$D" shell getprop ro.product.model 2>/dev/null | tr -d '\r')
MODEL_SQL=${MODEL//\'/\'\'}

# A DEV inherited from the shell is how this test silently measured the wrong phone: an
# exported DEV from an earlier run pointed at the seeded placeholder row, adb hiccuped so
# MODEL came back empty, both the model lookup and its guard were skipped, and six
# minutes were spent waiting for a row that will never check in. The override now needs
# its own name, and an unknown model fails closed instead of disabling the check.
if [ -n "${DEV:-}" ]; then
  if [ "${PD_ALLOW_DEV:-0}" = "1" ]; then
    say "using DEV from the environment (PD_ALLOW_DEV=1)"
  else
    say "ignoring inherited DEV=${DEV:0:8}…; set PD_DEV=… (and PD_ALLOW_DEV=1) to choose one"
    DEV=""
  fi
fi

if [ -z "${MODEL_SQL:-}" ]; then
  say "the phone reported no model (adb getprop returned nothing); refusing to guess which row it is"
  say "re-check with: adb -s $D shell getprop ro.product.model"
  exit 1
fi

if [ -z "${DEV:-}" ]; then
  DEV=$(P "select id from public.devices where enrollment_state='active' and model = '${MODEL_SQL}' order by created_at desc limit 1")
fi
if [ -z "${DEV:-}" ] && [ "${ALLOW_MODEL_MISMATCH:-0}" = "1" ]; then
  DEV=$(P "select id from public.devices where enrollment_state='active' order by created_at desc limit 1")
fi
[ -n "$DEV" ] || {
  say "no active device row for a '$MODEL_SQL': pair this phone first"
  say "the rows that exist are:"
  docker exec "$DB_CONTAINER" psql -U postgres -c "select id, nickname, model, last_seen_at from public.devices order by created_at desc limit 5;" >&2
  exit 1
}

# A row that has never checked in cannot adopt a policy, so waiting on it is not a test
# of the limit — it is a test of patience. Refuse now, with the age of the last sync.
SEEN=$(P "select coalesce(extract(epoch from (now() - last_seen_at))::int, -1) from public.devices where id='${DEV}'")
if [ -z "${SEEN:-}" ] || [ "${SEEN:--1}" -lt 0 ] || [ "$SEEN" -gt 900 ]; then
  say "device ${DEV:0:8}… last checked in ${SEEN}s ago (never, if -1); a policy cannot reach it"
  say "open the app on the phone so it syncs, then run this again"
  exit 1
fi
say "device ${DEV:0:8}… ('$MODEL_SQL') last checked in ${SEEN}s ago"

# A DEV that names a different phone than the one on the cable makes every later
# assertion meaningless, so say so instead of measuring someone else's handset.
DEV_MODEL=$(Praw "select coalesce(model,'') from public.devices where id='${DEV}'")
# Compare without whitespace on both sides: the database read above runs through
# `tr -d '[:space:]'`, so a model with a space ("WayDroid arm64 Device") compares
# unequal to itself and a matching phone would be refused as the wrong one.
same_model() { [ "$(printf '%s' "$1" | tr -d '[:space:]')" = "$(printf '%s' "$2" | tr -d '[:space:]')" ]; }
if [ -n "$MODEL_SQL" ] && [ -n "$DEV_MODEL" ] && ! same_model "$DEV_MODEL" "$MODEL_SQL"; then
  say "device ${DEV:0:8}… is a '$DEV_MODEL', but '$D' is a '$MODEL_SQL'"
  say "refusing to publish a budget for one phone and test another (ALLOW_MODEL_MISMATCH=1 overrides)"
  [ "${ALLOW_MODEL_MISMATCH:-0}" = "1" ] || exit 1
fi
# The guard is an accessibility service, and it is off by default on a fresh image. With
# it off, "no block screen" is not a product failure — the product was never running — and
# the run would report the wrong verdict for the wrong reason.
A11Y=$(adb -s "$D" shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r')
case "$A11Y" in
  *com.jeffers.phonediary*) : ;;
  *)
    say "the guard's accessibility service is not enabled: $A11Y"
    say "enable it with:"
    say "  adb -s $D shell settings put secure enabled_accessibility_services com.jeffers.phonediary/com.jeffers.phonediary.guard.AppGuardService"
    say "  adb -s $D shell settings put secure accessibility_enabled 1"
    exit 4 ;;
esac
say "accessibility service enabled"

# The activity to launch, asked of the phone. Only the browser happens to use
# `.MainActivity`, so a harness that assumes it can only ever test the browser —
# which matters when the browser already carries a same-day grant from an earlier
# "more time" test and another app would prove the published limit exactly.
launch_activity() {
  adb -s "$D" shell cmd package resolve-activity --brief "$1" 2>/dev/null |
    tr -d '\r' | tail -1
}

PKG=${PKG:-org.lineageos.jelly}
BUDGET=${BUDGET:-60}
say "device ${DEV:0:8}… budget ${BUDGET}s for ${PKG}"

BASELINE=$(P "select count(*) from public.device_events where device_id='${DEV}' and event_type='LIMIT_REACHED'")
say "LIMIT_REACHED baseline: ${BASELINE}"

say "publishing ${BUDGET}s budget"
OUT=$(bash tools/publish-policy.sh "$DEV" "$BUDGET" "$PKG" 2>&1); echo "$OUT" | tail -2
REV=$(echo "$OUT" | sed -n 's/.*revision[^0-9]*\([0-9]\+\).*/\1/p' | head -1)
[ -n "$REV" ] || { say "ERROR: no revision in publish output"; exit 1; }

say "waiting for the phone to adopt revision ${REV}"
# `am start` on an activity that is already foreground is a no-op, so it never
# resumes and the app's on-resume sync never fires. That is exactly what happened
# here: the phone synced at 15:33, the policy was published at 15:35, and twenty
# `am start` calls later the phone still had no revision — the harness was polling a
# phone it had never asked to do anything. Background it first, then start it.
SYNC_AT=$(Praw "select coalesce(last_seen_at::text,'-') from public.devices where id='${DEV}'")
CUR=""
for i in $(seq 1 20); do
  # The target row can vanish underneath a long run: `supabase db reset` (or dev-seed)
  # deletes every device, and the phone re-enrolls under a new id. Without this check
  # the loop keeps reading an empty row and reports "the phone synced but never adopted
  # revision N", which blames the app for a test-environment event. It cost an hour once.
  if [ "$(P "select count(*) from public.devices where id='${DEV}'")" = "0" ]; then
    NOW_ENROLLED=$(Praw "select left(id::text,8)||' ('||coalesce(model,'unknown model')||')' from public.devices where enrollment_state='active' order by last_seen_at desc nulls last limit 1")
    say "the device row ${DEV:0:8}… no longer exists: a db reset or dev-seed ran during this test."
    [ -n "$NOW_ENROLLED" ] && say "the phone is enrolled as ${NOW_ENROLLED} now; re-run to target it."
    exit 4
  fi
  CUR=$(P "select coalesce(last_policy_revision::text,'-') from public.devices where id='${DEV}'")
  say "device revision=${CUR} (want ${REV})"
  [ "$CUR" = "$REV" ] && break

  adb -s "$D" shell input keyevent KEYCODE_HOME >/dev/null 2>&1
  sleep 2
  adb -s "$D" shell am start -n com.jeffers.phonediary/.MainActivity >/dev/null 2>&1
  sleep 12

  SEEN=$(Praw "select coalesce(last_seen_at::text,'-') from public.devices where id='${DEV}'")
  if [ "$i" -ge 2 ] && [ "$SEEN" = "$SYNC_AT" ]; then
    say "the phone has not reached the server since ${SYNC_AT}: this is a sync failure, not a policy one"
    say "check: is the app paired, is the stack up, does the APK point at this host?"
    exit 3
  fi
  SYNC_AT="$SEEN"
done
[ "$CUR" = "$REV" ] || { say "TIMEOUT: the phone synced but never adopted revision ${REV}"; exit 2; }
pass "policy revision ${REV} adopted"

say "spending more than the budget: browser in the foreground for $((BUDGET + 30))s"
adb -s "$D" shell am start -n "$(launch_activity "$PKG")" >/dev/null 2>&1 ||
  adb -s "$D" shell monkey -p "$PKG" 1 >/dev/null 2>&1
sleep $((BUDGET + 30))

say "leaving and re-entering the browser — the guard evaluates on foreground"
adb -s "$D" shell input keyevent KEYCODE_HOME >/dev/null 2>&1; sleep 3
adb -s "$D" logcat -c 2>/dev/null
adb -s "$D" shell am start -n "$(launch_activity "$PKG")" >/dev/null 2>&1

BLOCKED=""
for _ in $(seq 1 18); do
  TOP=$(adb -s "$D" shell dumpsys activity activities 2>/dev/null | grep -m1 topResumedActivity || true)
  case "$TOP" in
    *BlockActivity*) BLOCKED=yes; break ;;
  esac
  sleep 5
done
if [ -n "$BLOCKED" ]; then
  pass "the guard blocked the app (BlockActivity is resumed)"
else
  bad "no block screen after $((BUDGET + 30))s of use against a ${BUDGET}s budget"
fi

# A block is not proof that the *published* budget was honoured. A "more time" grant from
# an earlier run raises a floor, and the app takes the larger of limit and floor — so a
# 60-second policy can block at 59 minutes, correctly. The earlier version of this script
# printed "publishing 60s budget" and PASSed without noticing, which would also have
# passed if the budget had been ignored entirely.
EFFECTIVE=$(adb -s "$D" logcat -d 2>/dev/null |
  sed -n "s/.*PD_GUARD: blocking ${PKG} (used=[0-9]*s budget=\([0-9]*\)s).*/\1/p" | tail -1)
if [ -n "$EFFECTIVE" ] && [ "$EFFECTIVE" != "$BUDGET" ]; then
  say "the guard blocked against ${EFFECTIVE}s, not the published ${BUDGET}s"
  if [ "${ALLOW_GRANT_DOMINATED:-0}" = "1" ]; then
    pass "blocked, with an earlier grant raising the budget (accepted: ALLOW_GRANT_DOMINATED=1)"
  else
    bad "an earlier 'more time' grant raised the budget past the published limit"
    say "  this run proved blocking works, not that ${BUDGET}s is honoured"
    say "  reset the phone from the portal to clear grants, or re-run with ALLOW_GRANT_DOMINATED=1"
  fi
elif [ -n "$EFFECTIVE" ]; then
  pass "the guard enforced exactly the published ${BUDGET}s budget"
fi

echo "--- guard log ---"
adb -s "$D" logcat -d 2>/dev/null | grep -E "PD_GUARD" | tail -3

echo "--- what the child sees ---"
adb -s "$D" shell uiautomator dump /sdcard/limit.xml >/dev/null 2>&1
# Any text at all is not evidence: an earlier version of this check read the browser's
# own homepage and called it a block screen, so a run with the guard switched off passed
# its second assertion while failing the first. Assert the block screen's own words.
if adb -s "$D" shell cat /sdcard/limit.xml 2>/dev/null | python3 -c "
import sys, re
xml = sys.stdin.read()
texts = [t for t in re.findall(r'text=\"([^\"]+)\"', xml) if t.strip()]
print('  ' + ' / '.join(texts[:4]))
sys.exit(0 if any('Time' in t and 'up' in t for t in texts) else 1)
"; then
  pass "the block screen explains itself"
else
  bad "the block screen is not on the phone's screen"
fi
adb -s "$D" exec-out screencap -p > /tmp/limit-screen.png 2>/dev/null

# The event is queued locally and rides the next sync; the interval is minutes, not
# seconds, so wait rather than sampling once. Foregrounding the app nudges the sync.
say "waiting for LIMIT_REACHED to reach the diary (baseline ${BASELINE})"
COUNT=$BASELINE
for _ in $(seq 1 24); do
  COUNT=$(P "select count(*) from public.device_events where device_id='${DEV}' and event_type='LIMIT_REACHED'")
  say "LIMIT_REACHED rows: ${COUNT}"
  [ "${COUNT:-0}" -gt "${BASELINE:-0}" ] && break
  # Same trap as above: `am start` while the block screen is already foreground never
  # resumes anything, so the queued event is never sent. Leave, then come back.
  adb -s "$D" shell input keyevent KEYCODE_HOME >/dev/null 2>&1
  sleep 2
  adb -s "$D" shell am start -n com.jeffers.phonediary/.MainActivity >/dev/null 2>&1
  sleep 18
done
if [ "${COUNT:-0}" -gt "${BASELINE:-0}" ]; then
  pass "the block was written into the diary"
else
  bad "no new LIMIT_REACHED row (the parent would see a gap with no explanation)"
fi

echo
echo "screenshot: /tmp/limit-screen.png"
if [ "$fail" = "0" ]; then
  echo "LIMIT ENFORCEMENT: PASS"
  exit 0
fi
echo "LIMIT ENFORCEMENT: FAIL"
exit 1
