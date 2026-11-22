#!/usr/bin/env bash
# Creates (idempotently) everything a development session needs:
#   - a parent account with a known password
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
docker exec -i supabase_db_phone-diary psql -U postgres -q -v ON_ERROR_STOP=1 \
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
  docker exec -i supabase_db_phone-diary psql -U postgres -q -v ON_ERROR_STOP=1 <<SQL
update public.signing_keys set status = 'retired' where status = 'active' and key_id <> '$KEY_ID';
insert into public.signing_keys (key_id, public_key_pem, status)
values ('$KEY_ID', '$PEM', 'active')
on conflict (key_id) do update set status = 'active';
SQL
  echo "signing key: $KEY_ID (active)"
else
  echo "warning: no public key at $PEM_PATH; publishing will fail until one is registered" >&2
fi

cat <<EOF

seeded:
  parent       $EMAIL / $PASSWORD
  user id      $USER_ID
  family id    $FAMILY_ID
  family name  $FAMILY_NAME
EOF
