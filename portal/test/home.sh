#!/usr/bin/env bash
# "Is she home?" end to end, through the portal as a parent would use it.
# Assumes the seeded family/device (tools/dev-seed.sh) and a local stack.
set -uo pipefail

# Location-independent: the checkout's path and the database container's name are both
# environment details. Hardcoding them meant these tests only ran on one machine — CI
# failed on the very first run with "No such file or directory" from a `cd`.
ROOT=${ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}
# shellcheck source=lib/magic-link.sh
. "$(dirname "${BASH_SOURCE[0]}")/lib/magic-link.sh"
DB_CONTAINER=${DB_CONTAINER:-$(docker ps --filter "name=supabase_db_" --format '{{.Names}}' | head -1)}
if [ -z "${DB_CONTAINER:-}" ]; then
  echo "error: no supabase_db_* container is running; start the stack with: supabase start" >&2
  exit 1
fi
# 8091 is the dev portal against the local stack. 8090 is the *deployment* (systemd,
# hosted backend), and pointing here by default made this check sign in with a locally
# minted token against the hosted project: one "no page" failure with no hint why.
BASE=${BASE:-http://127.0.0.1:8091}
health=$(curl -s --max-time 5 "$BASE/health/detail" 2>/dev/null || true)
target=$(python3 -c 'import json,sys;print(json.load(sys.stdin).get("target","unknown"))' <<<"$health" 2>/dev/null || echo unknown)
if [ "$target" != "127.0.0.1" ] && [ "$target" != "localhost" ]; then
  echo "error: $BASE reports target '$target'; this check needs a local portal." >&2
  echo "  (cd portal && PORT=8091 ./run.sh) ; BASE=http://127.0.0.1:8091 portal/test/home.sh" >&2
  exit 1
fi
FAMILY=d0d0d0d0-0000-0000-0000-000000000001
DEVICE=${DEVICE:-$(docker exec "$DB_CONTAINER" psql -U postgres -tAc \
  "select id from public.devices where family_id='$FAMILY' order by created_at limit 1" | tr -d '[:space:]')}
# A reset database has the family but no devices, and every later assertion then fails
# with `invalid input syntax for type uuid: ""` — nine misleading failures that look like
# a broken home card. Say what is actually missing, once.
if [ -z "${DEVICE:-}" ]; then
  echo "error: no device in family $FAMILY — the seeded device is missing." >&2
  echo "  run: ./tools/dev-seed.sh" >&2
  exit 1
fi

JAR=$(mktemp)
fail=0
pass() { printf '  PASS  %s\n' "$1"; }
bad()  { printf '  FAIL  %s\n' "$1"; fail=1; }
g() { grep -qi -- "$2" <<<"$1"; }
PSQL=(docker exec -i "$DB_CONTAINER" psql -U postgres -tAc)

echo "== a parent signs in =="
SRK=$(cd "$ROOT" && npx supabase status -o env 2>/dev/null | sed -n 's/^SERVICE_ROLE_KEY="\(.*\)"$/\1/p')
API=$(cd "$ROOT" && npx supabase status -o env 2>/dev/null | sed -n 's/^API_URL="\(.*\)"$/\1/p')
HASH=$(curl -s -X POST "$API/auth/v1/admin/generate_link" -H "apikey: $SRK" \
  -H "Authorization: Bearer $SRK" -H 'content-type: application/json' \
  -d '{"type":"magiclink","email":"portal@local.test"}' |
  python3 -c 'import json,sys;print(json.load(sys.stdin).get("hashed_token",""))')
pay_magic_link "$BASE" "$JAR" "$HASH" >/dev/null
PAGE=$(curl -s -b "$JAR" -c "$JAR" "$BASE/f/$FAMILY")
[ -n "$PAGE" ] && pass "family page renders" || { bad "no page"; exit 1; }
CSRF=$(sed -n 's/.*name="csrf" value="\([^"]*\)".*/\1/p' <<<"$PAGE" | head -1)

echo "== with no location reported, home says why instead of guessing =="
# The panel is per family, so clear location for every phone in it. Deleting only the
# first device's samples passed while the family had one phone and broke the moment a
# second was paired.
"${PSQL[@]}" "delete from public.device_events where device_id in (select id from public.devices where family_id='$FAMILY') and event_type='LOCATION_SAMPLE'" >/dev/null
"${PSQL[@]}" "delete from public.family_home where family_id='$FAMILY'" >/dev/null
PAGE=$(curl -s -b "$JAR" -c "$JAR" "$BASE/f/$FAMILY")
g "$PAGE" "Location is only recorded when it is switched on" \
  && pass "says location is off rather than showing a blank map" \
  || bad "no explanation without a location"

echo "== the phone reports a place, and the parent declares home =="
"${PSQL[@]}" "insert into public.device_events (family_id, device_id, event_id, event_type, observed_at, recorded_at, consent_category, payload, retention_expires_at)
values ('$FAMILY','$DEVICE',gen_random_uuid(),'LOCATION_SAMPLE', now() - interval '4 minutes', now() - interval '4 minutes','location',
 '{\"latitude\":39.5296,\"longitude\":-119.8138,\"accuracy_m\":12,\"provider\":\"gps\",\"precision\":\"exact\"}', now() + interval '30 days')" >/dev/null
PAGE=$(curl -s -b "$JAR" -c "$JAR" "$BASE/f/$FAMILY")
g "$PAGE" "Use the last place as home" && pass "offers to use a place the phone actually reported" || bad "no set-home action"
g "$PAGE" "How close counts as home" && pass "asks how close counts as home" || bad "no radius choice"
g "$PAGE" "4 minutes ago" && pass "names the age of the fix it would use" || bad "the fix's age is not stated"

SET=$(curl -s -b "$JAR" -c "$JAR" -o /dev/null -w '%{redirect_url}' \
  -d "csrf=$CSRF" -d "source=last_seen" -d "radius_m=150" "$BASE/f/$FAMILY/home")
[[ "$SET" == *notice=home-set* ]] && pass "setting home redirects with a confirmation" || bad "redirect: $SET"
AFTER=$(curl -s -b "$JAR" -c "$JAR" "$BASE/f/$FAMILY?notice=home-set")
g "$AFTER" "Home is set" && pass "confirms home is set" || bad "no confirmation"
g "$AFTER" "At home" && pass "answers the question: at home" || bad "does not say at home"
g "$AFTER" "Forget where home is" && pass "offers to withdraw it" || bad "no clear action"

echo "== a phone 300 m away is not home =="
# No UPDATE: device_events is append-only, and the database is right to refuse. The new
# fix below is newer than the one that set home, which is all this step needs.
"${PSQL[@]}" "insert into public.device_events (family_id, device_id, event_id, event_type, observed_at, recorded_at, consent_category, payload, retention_expires_at)
values ('$FAMILY','$DEVICE',gen_random_uuid(),'LOCATION_SAMPLE', now() - interval '2 minutes', now() - interval '2 minutes','location',
 '{\"latitude\":39.5296,\"longitude\":-119.8103,\"accuracy_m\":20,\"provider\":\"gps\",\"precision\":\"exact\"}', now() + interval '30 days')" >/dev/null
AWAY=$(curl -s -b "$JAR" -c "$JAR" "$BASE/f/$FAMILY")
g "$AWAY" "from home" && pass "says how far from home when away" || bad "no distance when away"
g "$AWAY" "300 m from home" && pass "the distance is the measured one (~300 m)" || bad "distance wording missing"

echo "== withdrawing home leaves nothing inferred =="
CLEAR=$(curl -s -b "$JAR" -c "$JAR" -o /dev/null -w '%{redirect_url}' -d "csrf=$CSRF" "$BASE/f/$FAMILY/home/clear")
[[ "$CLEAR" == *notice=home-cleared* ]] && pass "clearing redirects with a confirmation" || bad "clear redirect: $CLEAR"
GONE=$(curl -s -b "$JAR" -c "$JAR" "$BASE/f/$FAMILY?notice=home-cleared")
g "$GONE" "Nothing is inferred" && pass "says nothing is inferred in its place" || bad "no such sentence"
ROWS=$("${PSQL[@]}" "select count(*) from public.family_home where family_id='$FAMILY'" | tr -d ' ')
[ "$ROWS" = "0" ] && pass "the row is gone" || bad "rows remain: $ROWS"

# Leave the seeded family as it was: no home, no synthetic fixes.
"${PSQL[@]}" "delete from public.device_events where device_id='$DEVICE' and event_type='LOCATION_SAMPLE'" >/dev/null

echo
[ "$fail" = "0" ] && echo "HOME CHECK OK" || echo "HOME CHECK FAILED"
exit "$fail"
