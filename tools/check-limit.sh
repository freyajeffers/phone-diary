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

D=${D:-192.168.240.112:5555}
export PATH=$HOME/Android/Sdk/platform-tools:$PATH
cd /home/freya/Projects/phone-diary

P() { docker exec supabase_db_phone-diary psql -U postgres -tAc "$1" | tr -d '[:space:]'; }
say() { printf '%s %s\n' "$(date +%H:%M:%S)" "$1"; }
pass() { printf '  PASS  %s\n' "$1"; }
bad() { printf '  FAIL  %s\n' "$1"; fail=1; }
fail=0

# The device id changes on every `db reset`, so a hard-coded one rots silently and the
# script "passes" by measuring nothing. Ask the database which phone is live.
DEV=${DEV:-$(P "select id from public.devices where enrollment_state='active' order by created_at desc limit 1")}
[ -n "$DEV" ] || { say "no active device: pair a phone first"; exit 1; }
PKG=${PKG:-org.lineageos.jelly}
BUDGET=${BUDGET:-60}
say "device ${DEV:0:8}… budget ${BUDGET}s for ${PKG}"

adb -s "$D" get-state >/dev/null 2>&1 || { say "device $D not reachable via adb"; exit 1; }

BASELINE=$(P "select count(*) from public.device_events where device_id='${DEV}' and event_type='LIMIT_REACHED'")
say "LIMIT_REACHED baseline: ${BASELINE}"

say "publishing ${BUDGET}s budget"
OUT=$(bash tools/publish-policy.sh "$DEV" "$BUDGET" "$PKG" 2>&1); echo "$OUT" | tail -2
REV=$(echo "$OUT" | sed -n 's/.*revision[^0-9]*\([0-9]\+\).*/\1/p' | head -1)
[ -n "$REV" ] || { say "ERROR: no revision in publish output"; exit 1; }

say "waiting for the phone to adopt revision ${REV} (opening the app so it syncs in the foreground)"
adb -s "$D" shell am start -n com.jeffers.phonediary/.MainActivity >/dev/null 2>&1
CUR=""
for _ in $(seq 1 20); do
  CUR=$(P "select coalesce(last_policy_revision::text,'-') from public.devices where id='${DEV}'")
  say "device revision=${CUR} (want ${REV})"
  [ "$CUR" = "$REV" ] && break
  adb -s "$D" shell am start -n com.jeffers.phonediary/.MainActivity >/dev/null 2>&1
  sleep 20
done
[ "$CUR" = "$REV" ] || { say "TIMEOUT: phone never adopted revision ${REV}"; exit 2; }
pass "policy revision ${REV} adopted"

say "spending more than the budget: browser in the foreground for $((BUDGET + 30))s"
adb -s "$D" shell am start -n "$PKG/.MainActivity" >/dev/null 2>&1 ||
  adb -s "$D" shell monkey -p "$PKG" 1 >/dev/null 2>&1
sleep $((BUDGET + 30))

say "leaving and re-entering the browser — the guard evaluates on foreground"
adb -s "$D" shell input keyevent KEYCODE_HOME >/dev/null 2>&1; sleep 3
adb -s "$D" logcat -c 2>/dev/null
adb -s "$D" shell am start -n "$PKG/.MainActivity" >/dev/null 2>&1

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

echo "--- guard log ---"
adb -s "$D" logcat -d 2>/dev/null | grep -E "PD_GUARD" | tail -3

echo "--- what the child sees ---"
adb -s "$D" shell uiautomator dump /sdcard/limit.xml >/dev/null 2>&1
if adb -s "$D" shell cat /sdcard/limit.xml 2>/dev/null | python3 -c "
import sys, re
texts = [t for t in re.findall(r'text=\"([^\"]+)\"', sys.stdin.read()) if t.strip()]
print('  ' + ' / '.join(texts[:4]))
sys.exit(0 if texts else 1)
"; then
  pass "the block screen explains itself"
else
  bad "the block screen is blank"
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
  adb -s "$D" shell am start -n com.jeffers.phonediary/.MainActivity >/dev/null 2>&1
  sleep 20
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
