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
# The generated body has rules.apps and rules.exceptions only. It has no
# rules.collection.required, so a phone published through the defaults collects no
# location however capable it is, and nothing says why: the collector runs, finds the
# category is not required, and skips silently. Pass PD_BODY_FILE for a policy that
# exercises capture:
#
#   {"rules":{"apps":[],"capture":{"location_seconds":600},
#             "collection":{"required":["location"]},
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
  BODY="{\"rules\":{\"apps\":[{\"package\":\"$PACKAGE\",\"daily_budget_seconds\":$BUDGET}],\"exceptions\":[{\"kind\":\"emergency_calling\"}]}}"
fi

SIGNED=$(curl -s -X POST "$API_URL/functions/v1/sign-policy" \
  -H "Authorization: Bearer $TOKEN" -H "apikey: $ANON_KEY" -H 'Content-Type: application/json' \
  -d "{\"device_id\":\"$DEVICE\",\"body\":$BODY}")

if ! grep -q '"signature"' <<<"$SIGNED"; then
  echo "error: signing failed: $SIGNED" >&2
  exit 1
fi

EXPECTED=$(docker exec supabase_db_phone-diary psql -U postgres -tAc \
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
