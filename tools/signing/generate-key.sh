#!/usr/bin/env bash
# Generates an Ed25519 keypair for policy envelope signing.
#
#   tools/signing/generate-key.sh [key-id] [env-file]
#
# Private key:  written to the env file (default supabase/functions/.env.local,
#               gitignored, chmod 600) as base64 PKCS#8.
# Public key:   printed as an INSERT you can run against signing_keys.
#
# Rotation is: generate a new key id, register the public half, deploy the new
# private half to the sign-policy secrets, publish with the new key id, then
# retire the old row. Devices accept either key while both are trusted, so
# retire only after the fleet has seen a policy signed by the new one.

set -euo pipefail

KEY_ID="${1:-local-$(date +%Y%m%d%H%M)}"
ENV_FILE="${2:-supabase/functions/.env.local}"

if [[ ! "$KEY_ID" =~ ^[A-Za-z0-9._-]{3,64}$ ]]; then
  echo "error: key id must match ^[A-Za-z0-9._-]{3,64}\$" >&2
  exit 1
fi

if [[ -e "$ENV_FILE" ]]; then
  read -r -p "$ENV_FILE exists. Overwrite? [y/N] " reply
  [[ "$reply" =~ ^[Yy]$ ]] || { echo "aborted"; exit 1; }
fi

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

openssl genpkey -algorithm ED25519 -out "$tmp/private.pem"
openssl pkey -in "$tmp/private.pem" -pubout -out "$tmp/public.pem"

priv_b64="$(openssl pkey -in "$tmp/private.pem" -outform DER | base64 -w0)"
pub_pem="$(cat "$tmp/public.pem")"

# mkdir -p, not install -d: install tries to chmod an existing directory, which
# fails when that directory is a sticky one such as /tmp
mkdir -p "$(dirname "$ENV_FILE")"
umask 077
{
  echo "POLICY_SIGNING_KEY_ID=${KEY_ID}"
  echo "POLICY_SIGNING_KEY_PKCS8=${priv_b64}"
} > "$ENV_FILE"
chmod 600 "$ENV_FILE"

cat <<SQL
-- register the public half (run against your project):
insert into public.signing_keys (key_id, public_key_pem, status)
values ('${KEY_ID}', \$\$${pub_pem}\$\$, 'active');

-- private half written to ${ENV_FILE} (mode 600)
-- deploy it with: supabase secrets set POLICY_SIGNING_KEY_ID=${KEY_ID} \\
--                  POLICY_SIGNING_KEY_PKCS8=<value from that file>
SQL
