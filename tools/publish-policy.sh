
# Location-independent: the checkout's path and the database container's name are both
# environment details. Hardcoding them meant these tests only ran on one machine — CI
# failed on the very first run with "No such file or directory" from a `cd`.
ROOT=${ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}
DB_CONTAINER=${DB_CONTAINER:-$(docker ps --filter "name=supabase_db_" --format '{{.Names}}' | head -1)}
if [ -z "${DB_CONTAINER:-}" ]; then
  echo "error: no supabase_db_* container is running; start the stack with: supabase start" >&2
  exit 1
fi
#!/usr/bin/env bash
# Publishes a policy for a device through the real signing path, the same way
# the portal does: ask sign-policy for a signature over the canonical bytes,
# then call the publish RPC with it.
#
# Usage:
#   tools/publish-policy.sh <device-id> <budget-seconds> [package]
#
# Prints the revision and sha256 on success. Requires the local stack and
# `supabase functions serve sign-policy` to be running.
#
# The generated body requires `usage` (the diary's own subject) and says so on the
# terminal. A policy whose rules.collection.required is empty collects nothing on
# purpose — the device generates only categories that are required — so it is refused
# unless PD_ALLOW_NO_COLLECTION=1 is set, because the alternative is a test that looks
# like it is checking capture and is silently checking nothing.
#
# Pass PD_BODY_FILE for a policy that exercises something else:
#
#   {"rules":{"apps":[],"capture":{"location_seconds":600},
#             "collection":{"required":["usage","location"]},
#             "exceptions":[{"kind":"emergency_calling"}]}}

set -euo pipefail
cd "$(dirname "$0")/.."

DEVICE=${1:?usage: publish-policy.sh <device-id> <budget-seconds> [package]}
BUDGET=${2:?usage: publish-policy.sh <device-id> <budget-seconds> [package]}
PACKAGE=${3:-com.android.settings}

EMAIL=${PD_PARENT_EMAIL:-portal@local.test}
PASSWORD=${PD_PARENT_PASSWORD:-portal-dev-password-1}

eval "$(npx supabase status -o env 2>/dev/null | grep -E '^(ANON_KEY|API_URL)=')"

TOKEN=$(curl -s -X POST "$API_URL/auth/v1/token?grant_type=password" \
  -H "apikey: $ANON_KEY" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}" \
  | python3 -c "import sys,json;print(json.load(sys.stdin).get('access_token',''))")
[[ -n "$TOKEN" ]] || { echo "error: could not sign in as $EMAIL" >&2; exit 1; }

# PD_BODY_FILE overrides the generated body, for policies that need more than
# one app rule (collection requirements, bedtime, and so on).
if [[ -n "${PD_BODY_FILE:-}" ]]; then
  BODY=$(cat "$PD_BODY_FILE")
else
  BODY="{\"rules\":{\"apps\":[{\"package\":\"$PACKAGE\",\"daily_budget_seconds\":$BUDGET}],\"collection\":{\"required\":[\"usage\"]},\"exceptions\":[{\"kind\":\"emergency_calling\"}]}}"
fi

# Say what this policy actually collects, and refuse a policy that collects nothing
# unless that is the intent. `rules.collection.required` is the whole vocabulary the
# device understands: a category absent from it is never generated, not generated and
# filtered, so an empty list is a policy that records nothing at all.
PD_BODY="$BODY" python3 - <<'PY_CHECK'
import json, os, sys

body = json.loads(os.environ["PD_BODY"])
required = ((body.get("rules") or {}).get("collection") or {}).get("required") or []
known = {"usage", "screen", "notification_text", "screen_text", "location"}

unknown = [c for c in required if c not in known]
if unknown:
    sys.exit(f"error: unknown collection categories {unknown}; the device knows {sorted(known)}")

if not required:
    if os.environ.get("PD_ALLOW_NO_COLLECTION") == "1":
        print("collecting: nothing (allowed by PD_ALLOW_NO_COLLECTION=1)", file=sys.stderr)
        sys.exit(0)
    sys.exit(
        "error: this policy requires no collection, so the phone will record nothing.\n"
        "       add rules.collection.required (usage, screen, notification_text, "
        "screen_text, location),\n"
        "       or set PD_ALLOW_NO_COLLECTION=1 if that is really the test."
    )

print("collecting: " + ", ".join(required), file=sys.stderr)
PY_CHECK

SIGNED=$(curl -s -X POST "$API_URL/functions/v1/sign-policy" \
  -H "Authorization: Bearer $TOKEN" -H "apikey: $ANON_KEY" -H 'Content-Type: application/json' \
  -d "{\"device_id\":\"$DEVICE\",\"body\":$BODY}")

if ! grep -q '"signature"' <<<"$SIGNED"; then
  echo "error: signing failed: $SIGNED" >&2
  exit 1
fi

EXPECTED=$(docker exec "$DB_CONTAINER" psql -U postgres -tAc \
  "select coalesce(max(current_revision), 0) from public.policies where device_id = '$DEVICE';")

python3 - "$SIGNED" "$EXPECTED" "$DEVICE" "$BODY" <<'PY' > /tmp/pd-publish.json
import json, sys
signed, expected, device, body = sys.argv[1], int(sys.argv[2]), sys.argv[3], json.loads(sys.argv[4])
print(json.dumps({
    "p_device": device,
    "p_expected_revision": expected,
    "p_body": body,
    "p_signature": json.loads(signed)["signature"],
    "p_signing_key_id": json.loads(signed)["key_id"],
}))
PY

RESULT=$(curl -s -X POST "$API_URL/rest/v1/rpc/rpc_publish_policy_v1" \
  -H "Authorization: Bearer $TOKEN" -H "apikey: $ANON_KEY" -H 'Content-Type: application/json' \
  -d @/tmp/pd-publish.json)
rm -f /tmp/pd-publish.json

echo "$RESULT"
