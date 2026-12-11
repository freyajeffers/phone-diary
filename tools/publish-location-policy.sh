#!/usr/bin/env bash
# Publishes a policy that actually asks for location, using the portal's Advanced form
# so the revision is signed like any parent's would be. Nothing here is hand-written
# JSON in a table.
set -uo pipefail

# Location-independent: the checkout's path and the database container's name are both
# environment details. Hardcoding them meant these tests only ran on one machine — CI
# failed on the very first run with "No such file or directory" from a `cd`.
ROOT=${ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}
# The emailed sign-in link renders a page whose button spends the token; this drives both
# halves, because a GET alone signs nobody in.
. "$ROOT/portal/test/lib/magic-link.sh"
DB_CONTAINER=${DB_CONTAINER:-$(docker ps --filter "name=supabase_db_" --format '{{.Names}}' | head -1)}
if [ -z "${DB_CONTAINER:-}" ]; then
  echo "error: no supabase_db_* container is running; start the stack with: supabase start" >&2
  exit 1
fi
BASE=${BASE:-http://127.0.0.1:8091}
# 8090 is the hosted deployment behind the systemd unit; writing a policy there is a
# production change. This script only ever drives a local portal.
case "$BASE" in
  http://127.0.0.1:*|http://localhost:*) ;;
  *) [ "${PD_ALLOW_REMOTE:-0}" = "1" ] || { echo "refusing to write to $BASE (set PD_ALLOW_REMOTE=1 to override)"; exit 1; } ;;
esac
FAMILY=d0d0d0d0-0000-0000-0000-000000000001
DEVICE=3377a0db-63c2-4cbd-a46f-aa3b09754ade
EMAIL=portal@local.test
JAR=$(mktemp)

SRK=$(cd "$ROOT" && npx supabase status -o env 2>/dev/null | sed -n 's/^SERVICE_ROLE_KEY="\(.*\)"$/\1/p')
API=$(cd "$ROOT" && npx supabase status -o env 2>/dev/null | sed -n 's/^API_URL="\(.*\)"$/\1/p')

HASH=$(curl -s -X POST "$API/auth/v1/admin/generate_link" \
  -H "apikey: $SRK" -H "Authorization: Bearer $SRK" -H 'content-type: application/json' \
  -d "{\"type\":\"magiclink\",\"email\":\"$EMAIL\"}" |
  python3 -c 'import json,sys;print(json.load(sys.stdin).get("hashed_token",""))')
pay_magic_link "$BASE" "$JAR" "$HASH" >/dev/null

PAGE=$(curl -s -b "$JAR" -c "$JAR" "$BASE/f/$FAMILY/devices/$DEVICE/policy/advanced")
CSRF=$(sed -n 's/.*name="csrf" value="\([^"]*\)".*/\1/p' <<<"$PAGE" | head -1)
[ -n "$CSRF" ] || { echo "no csrf — not signed in?"; exit 1; }

# Keep every interval the page currently shows: this form owns collection, and blanking
# a field would silently change capture rates the test is not about.
val() { sed -n "s/.*name=\"$1\" value=\"\([^\"]*\)\".*/\1/p" <<<"$PAGE" | head -1; }
SCREEN=$(val capture_screen_text); APPOPEN=$(val capture_app_open)
RESEED=$(val capture_usage_reseed); SYNC=$(val capture_sync)
[ -n "$RESEED" ] || RESEED=300
[ -n "$SYNC" ] || SYNC=15
echo "current intervals: screen=$SCREEN app_open=$APPOPEN reseed=$RESEED sync=$SYNC"

OUT=$(curl -s -b "$JAR" -c "$JAR" -o /tmp/adv.out -w '%{http_code}' \
  -d "csrf=$CSRF" -d "section=advanced" \
  -d "require_category=usage" -d "require_category=screen" \
  -d "require_category=notifications" -d "require_category=location" \
  -d "location_provider=fused" -d "location_provider=passive" \
  -d "location_provider=gps" -d "location_provider=network" -d "location_provider=pd_debug" \
  -d "capture_location_minutes=10" \
  --data-urlencode "capture_screen_text=$SCREEN" \
  --data-urlencode "capture_app_open=$APPOPEN" \
  --data-urlencode "capture_usage_reseed=$RESEED" \
  --data-urlencode "capture_sync=$SYNC" \
  "$BASE/f/$FAMILY/devices/$DEVICE/policy")
echo "POST /policy → $OUT"
grep -oE 'notice[^>]*>[^<]{0,90}' /tmp/adv.out | head -3

docker exec "$DB_CONTAINER" psql -U postgres -tAc \
  "select revision||' | '||(body->'rules'->'collection'->'required')::text||' | providers '||coalesce((body->'rules'->'capture'->'location_providers')::text,'none')||' | '||(body->'rules'->'capture'->>'location_seconds')||'s'
   from public.policy_revisions where device_id='$DEVICE' order by revision desc limit 1;"
