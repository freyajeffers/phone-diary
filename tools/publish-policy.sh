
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
# The signature is the v2 envelope (Wave S0-2B retired the first one): it names
# the revision it was signed for and carries the tagged bytes it covers, so both
# travel to `rpc_publish_policy_v2` untouched. This tool used to post the
# signature to `rpc_publish_policy_v1`, which after the cutover would have failed
# verification — or, worse, looked like a publish while the phone refused the
# revision and kept its old limits. A v1 answer from the signing function is
# refused here by name for the same reason.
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

# Where sign-policy lives. $FUNCTIONS (what portal/test/e2e.sh configures for the
# functions server its checks are aimed at) wins when it is set; the stack's own
# gateway is only the fallback. A trailing slash would double up, so it is shed.
if [[ -n "${FUNCTIONS:-}" ]]; then
  FUNCTIONS=${FUNCTIONS%/}
elif [[ -n "${API_URL:-}" ]]; then
  FUNCTIONS=$API_URL/functions/v1
else
  echo "error: no signing endpoint: set FUNCTIONS, or start the stack with: supabase start" >&2
  exit 1
fi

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

SIGNED=$(curl -s -X POST "$FUNCTIONS/sign-policy" \
  -H "Authorization: Bearer $TOKEN" -H "apikey: $ANON_KEY" -H 'Content-Type: application/json' \
  -d "{\"device_id\":\"$DEVICE\",\"body\":$BODY}")

if ! grep -q '"signature"' <<<"$SIGNED"; then
  echo "error: signing failed: $SIGNED" >&2
  exit 1
fi

# What the envelope binds, checked before anything is published. `expected_revision`
# is the revision the signature names — publishing it against any other one is a
# payload the database refuses, so the tool does not need to ask the database what
# the current revision is (and must not: a revision that landed in between would be
# stamped onto a signature that never covered it).
PD_SIGNED="$SIGNED" python3 - <<'PY_ENVELOPE'
import json, os, sys

signed = json.loads(os.environ["PD_SIGNED"])
if signed.get("envelope_version") != 2:
    sys.exit(
        "error: the signing function answered with a retired v1 envelope, so nothing\n"
        "       was published. The function running on this stack is older than the\n"
        "       Wave S0-2B cutover; restart `supabase functions serve sign-policy`."
    )
if not isinstance(signed.get("expected_revision"), int) or signed["expected_revision"] < 0:
    sys.exit("error: the signing function did not name the revision it signed")
if not isinstance(signed.get("signed_payload"), str) or not signed["signed_payload"]:
    sys.exit("error: the signing function did not return the bytes it signed")
PY_ENVELOPE

PD_SIGNED="$SIGNED" PD_DEVICE="$DEVICE" PD_BODY="$BODY" python3 - <<'PY' > /tmp/pd-publish.json
import json, os

signed = json.loads(os.environ["PD_SIGNED"])
print(json.dumps({
    "p_device": os.environ["PD_DEVICE"],
    # The signature binds this revision, so it is the only one that can succeed.
    "p_expected_revision": signed["expected_revision"],
    "p_body": json.loads(os.environ["PD_BODY"]),
    "p_signature": signed["signature"],
    "p_signing_key_id": signed["key_id"],
    "p_envelope_version": 2,
    "p_signed_payload": signed["signed_payload"],
}))
PY

RESULT=$(curl -s -X POST "$API_URL/rest/v1/rpc/rpc_publish_policy_v2" \
  -H "Authorization: Bearer $TOKEN" -H "apikey: $ANON_KEY" -H 'Content-Type: application/json' \
  -d @/tmp/pd-publish.json)
rm -f /tmp/pd-publish.json

echo "$RESULT"
