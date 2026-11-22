#!/usr/bin/env bash
# Starts the local Supabase stack with the Google provider configured.
#
# The client secret is not in the repository: it lives in
# ~/.config/phone-diary/google-oauth.env (mode 0600), which this script sources.
# config.toml refers to these by name (env(PD_GOOGLE_CLIENT_ID)), so a checkout
# without that file simply starts without Google sign-in rather than failing.
set -euo pipefail
cd "$(dirname "$0")/.."

CREDS=${PD_GOOGLE_ENV:-$HOME/.config/phone-diary/google-oauth.env}
if [[ -f "$CREDS" ]]; then
  set -a
  # shellcheck disable=SC1090
  source "$CREDS"
  set +a
  echo "google provider: configured"
else
  echo "google provider: no credentials at $CREDS — starting without it" >&2
fi

exec npx supabase start "$@"
