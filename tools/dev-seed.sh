#!/usr/bin/env bash
# Creates (idempotently) everything a development session needs:
#   - a parent account with a development password (the portal itself offers
#     magic link, Google, and passkeys; the password exists for local tooling)
#   - a family owned by that parent
#   - the active policy signing key, so publishing works
#
# Usage:
#   tools/dev-seed.sh [public-key.pem]
#
# The public key defaults to the one matching supabase/functions/.env.local's
# private key, which lives outside the repo at ~/.hermes/cache/scratch/pd-signing.
# Prints the family id and credentials on success.

set -euo pipefail

# Location-independent: the checkout's path and the database container's name are both
# environment details. Hardcoding them meant these tests only ran on one machine — CI
# failed on the very first run with "No such file or directory" from a `cd`.
ROOT=${ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}
DB_CONTAINER=${DB_CONTAINER:-$(docker ps --filter "name=supabase_db_" --format '{{.Names}}' | head -1)}
if [ -z "${DB_CONTAINER:-}" ]; then
  echo "error: no supabase_db_* container is running; start the stack with: supabase start" >&2
  exit 1
fi
cd "$(dirname "$0")/.."

EMAIL=${PD_PARENT_EMAIL:-portal@local.test}
PASSWORD=${PD_PARENT_PASSWORD:-portal-dev-password-1}
FAMILY_NAME=${PD_FAMILY_NAME:-Jeffers Household}
FAMILY_ID=${PD_FAMILY_ID:-d0d0d0d0-0000-0000-0000-000000000001}
KEY_ID=${PD_SIGNING_KEY_ID:-local-dev-1}
PEM_PATH=${1:-$HOME/.hermes/cache/scratch/pd-signing/pub.pem}

eval "$(npx supabase status -o env 2>/dev/null | grep -E '^(ANON_KEY|API_URL)=')"
if [[ -z "${ANON_KEY:-}" ]]; then
  echo "error: local stack not running (npx supabase start)" >&2
  exit 1
fi

# Sign up if needed, then always sign in so we have a token to work with.
curl -s -o /dev/null -X POST "$API_URL/auth/v1/signup" \
  -H "apikey: $ANON_KEY" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}" || true

# An account that already exists — created by a magic link, or left over from an earlier
# run — keeps whatever password it had, which may be none. Signup is then a no-op, the
# password grant below fails, and this script reports "could not sign in" for an account
# that is sitting right there. Set the password explicitly: the dev password exists for
# tooling, never for the portal's UI.
SRK=${SERVICE_ROLE_KEY:-$(npx supabase status -o env 2>/dev/null | sed -n 's/^SERVICE_ROLE_KEY="\(.*\)"$/\1/p')}
USER_ID=$(curl -s "$API_URL/auth/v1/admin/users?page=1&per_page=200" \
  -H "apikey: $SRK" -H "Authorization: Bearer $SRK" \
  | python3 -c "import sys,json;d=json.load(sys.stdin);print(next((u['id'] for u in d.get('users',[]) if u.get('email')=='$EMAIL'),''))" 2>/dev/null || true)

if [[ -n "${USER_ID:-}" && -n "${SRK:-}" ]]; then
  curl -s -o /dev/null -X PUT "$API_URL/auth/v1/admin/users/$USER_ID" \
    -H "apikey: $SRK" -H "Authorization: Bearer $SRK" -H 'Content-Type: application/json' \
    -d "{\"password\":\"$PASSWORD\",\"email_confirm\":true}" || true
fi

TOKEN=$(curl -s -X POST "$API_URL/auth/v1/token?grant_type=password" \
  -H "apikey: $ANON_KEY" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}" \
  | python3 -c "import sys,json;d=json.load(sys.stdin);print(d.get('access_token',''))")

if [[ -z "$TOKEN" ]]; then
  echo "error: could not sign in as $EMAIL" >&2
  exit 1
fi

USER_ID=$(curl -s "$API_URL/auth/v1/user" -H "apikey: $ANON_KEY" -H "Authorization: Bearer $TOKEN" \
  | python3 -c "import sys,json;print(json.load(sys.stdin)['id'])")

# Direct inserts: the point is to have fixtures before any RPC that needs them.
docker exec -i "$DB_CONTAINER" psql -U postgres -q -v ON_ERROR_STOP=1 \
  -v user_id="$USER_ID" -v family_id="$FAMILY_ID" -v family_name="$FAMILY_NAME" <<'SQL'
insert into public.users (id, display_name)
values (:'user_id', 'Parent') on conflict (id) do nothing;

insert into public.families (id, name, created_by)
values (:'family_id', :'family_name', :'user_id') on conflict (id) do nothing;

insert into public.family_memberships (family_id, user_id, role, status)
values (:'family_id', :'user_id', 'owner', 'active')
on conflict (family_id, user_id) do update set status = 'active', role = 'owner';
SQL

if [[ -f "$PEM_PATH" ]]; then
  PEM=$(cat "$PEM_PATH")
  docker exec -i "$DB_CONTAINER" psql -U postgres -q -v ON_ERROR_STOP=1 <<SQL
update public.signing_keys set status = 'retired' where status = 'active' and key_id <> '$KEY_ID';
insert into public.signing_keys (key_id, public_key_pem, status)
values ('$KEY_ID', '$PEM', 'active')
on conflict (key_id) do update set status = 'active';
SQL
  echo "signing key: $KEY_ID (active)"
else
  echo "warning: no public key at $PEM_PATH; publishing will fail until one is registered" >&2
fi

# A demo device with usage, so the portal has something to render and
# portal/test/e2e.sh has stable fixtures to assert against.
docker exec -i "$DB_CONTAINER" psql -U postgres -q -v ON_ERROR_STOP=1 \
  -v family_id="$FAMILY_ID" -v user_id="$USER_ID" <<'SQL'
-- Six hours old, not brand new: the fixture reports 2h 15m of use today, and a phone
-- created a moment ago cannot have been used for 2h 15m. The server caps a day at the
-- time it contains, so a device seeded "now" with hours of usage renders as a clamp
-- instead of the total this file is here to demonstrate (still under 24h, so the page
-- keeps saying "since this phone was set up").
insert into public.devices (id, family_id, user_id, nickname, model, platform,
                            public_key_pem, key_fingerprint, enrollment_state,
                            policy_state, last_seen_at, last_policy_revision, created_at)
values ('d0d0d0d0-0000-0000-0000-0000000000d1', :'family_id', null,
        'Freya phone', 'Pixel 7a', 'android', 'seed-key', 'fp-seed-demo',
        'active', 'active', now() - interval '4 minutes', 1, now() - interval '6 hours')
on conflict (id) do update set created_at = excluded.created_at;

-- The current signer is v2-only. Keep the demo phone's last capability report
-- aligned with that release so local portal fixtures can publish policies.
insert into public.device_capabilities (device_id, capability, state)
values ('d0d0d0d0-0000-0000-0000-0000000000d1', 'envelope_v2', 'granted')
on conflict (device_id, capability) do update set state = excluded.state, checked_at = now();

insert into public.usage_buckets (family_id, device_id, local_date, package_name,
                                  category, foreground_seconds, source, completeness)
values
  (:'family_id', 'd0d0d0d0-0000-0000-0000-0000000000d1', current_date,
   'com.android.chrome', 'browser', 5400, 'usage_stats', 'complete'),
  (:'family_id', 'd0d0d0d0-0000-0000-0000-0000000000d1', current_date,
   'com.instagram.android', 'social', 2700, 'usage_stats', 'complete'),
  (:'family_id', 'd0d0d0d0-0000-0000-0000-0000000000d1', current_date - 1,
   'com.android.chrome', 'browser', 4200, 'usage_stats', 'complete')
on conflict do nothing;

insert into public.policies (family_id, device_id, current_revision, status, created_by)
values (:'family_id', 'd0d0d0d0-0000-0000-0000-0000000000d1', 1, 'published', :'user_id')
on conflict do nothing;

insert into public.policy_revisions (policy_id, family_id, device_id, revision, body,
                                     envelope, body_sha256, signature, signing_key_id, published_by)
select p.id, p.family_id, p.device_id, 1,
       '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]}}'::jsonb,
       jsonb_build_object('policy_id', p.id, 'device_id', p.device_id, 'revision', 1,
                          'signature', 'seed-signature-aaaaaaaaaaaaaaaa',
                          'key_id', 'seed', 'issued_at', now()),
       'seed', 'seed-signature-aaaaaaaaaaaaaaaa', 'seed', :'user_id'
from public.policies p
where p.device_id = 'd0d0d0d0-0000-0000-0000-0000000000d1'
on conflict do nothing;
SQL

# `db reset` empties signing_keys while the private half survives in functions/.env.local,
# so every publish afterwards fails with a bare VALIDATION_FAILED — the RPC's "signature
# required"/"unknown signing key" arrives as a code with no detail. Re-register the public
# half derived from the private key that is already there, so the seed leaves the stack able
# to sign.
ENV_LOCAL="$(dirname "$0")/../supabase/functions/.env.local"
if [[ -f "$ENV_LOCAL" ]]; then
  KEY_ID="$(sed -n 's/^POLICY_SIGNING_KEY_ID=//p' "$ENV_LOCAL")"
  B64="$(sed -n 's/^POLICY_SIGNING_KEY_PKCS8=//p' "$ENV_LOCAL")"
  if [[ -n "$KEY_ID" && -n "$B64" ]]; then
    tmp="$(mktemp -d)"
    printf '%s' "$B64" | base64 -d > "$tmp/k.der"
    if openssl pkey -inform DER -in "$tmp/k.der" -pubout -out "$tmp/k.pub" 2>/dev/null; then
      # The upsert must never name the key material: guard_signing_key_transition refuses
      # any update that changes public_key_pem (IMMUTABLE_COLUMNS), so re-seeding over a
      # row this script's earlier PEMPath block just wrote failed every time. A row that
      # exists is already the same key (both halves derive from one .env.local); only its
      # status needs restoring.
      { echo "update public.signing_keys set status = 'retired' where status = 'active' and key_id <> '$KEY_ID';"
        echo "insert into public.signing_keys (key_id, public_key_pem, status) values ('$KEY_ID', \$pem\$"
        cat "$tmp/k.pub"
        echo "\$pem\$, 'active') on conflict (key_id) do update set status = 'active', retired_at = null;"; } | docker exec -i "$DB_CONTAINER" psql -U postgres -q -v ON_ERROR_STOP=1 >/dev/null
      echo "  signing key  re-registered $KEY_ID (public half derived from the private in .env.local)"
    fi
    rm -rf "$tmp"
  fi
fi

# The seed policy above is a placeholder signed with the throwaway "seed" key and is the
# current revision. After a db reset that is not the key the signing function holds, so the
# first real publish would fail with signing_key_mismatch. Sign one bootstrap revision with
# the active key and publish it, so the seed leaves a current policy the server will sign
# against. Best effort: a stack without the function still seeds, but publishes need it.
python3 - "$API_URL" "$ANON_KEY" "$TOKEN" <<'PY'
import json, sys, urllib.request, urllib.error
api, anon, token = sys.argv[1:4]
device = "d0d0d0d0-0000-0000-0000-0000000000d1"
body = {"rules": {"apps": [], "exceptions": [{"kind": "emergency_calling"}]},
        "capture": {}, "collection": {"required": []}}

def post(path, payload):
    req = urllib.request.Request(
        api + path, data=json.dumps(payload).encode(),
        headers={"apikey": anon, "Authorization": "Bearer " + token,
                 "content-type": "application/json"}, method="POST")
    try:
        r = urllib.request.urlopen(req, timeout=30)
        return r.status, r.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()

st, sig = post("/functions/v1/sign-policy", {"device_id": device, "body": body})
if st != 200:
    print(f"warning: bootstrap sign failed ({st}): {sig[:200]}")
    sys.exit(0)
s = json.loads(sig)
args = {"p_device": device, "p_expected_revision": 1, "p_body": body,
        "p_signature": s["signature"], "p_signing_key_id": s["key_id"],
        "p_envelope_version": 2, "p_signed_payload": s["signed_payload"]}
st, res = post("/rest/v1/rpc/rpc_publish_policy_v2", args)
if st != 200:
    print(f"warning: bootstrap publish failed ({st}): {res[:300]}")
    sys.exit(0)
print(f"bootstrap policy: revision 2 signed with {s['key_id']}")
PY

# The receipt key is generated by the migration into deletion_receipt_keys, so a reset
# carries a fresh one with it and no operator has to remember a setting.

cat <<EOF

seeded:
  parent       $EMAIL / $PASSWORD
  user id      $USER_ID
  family id    $FAMILY_ID
  family name  $FAMILY_NAME
EOF
