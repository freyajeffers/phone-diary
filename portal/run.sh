#!/usr/bin/env bash
# Starts the portal, replacing a previous instance that still holds the port.
#
# Why: a portal left running from an earlier step keeps serving old code while
# answering /health with 200, and a new instance dies with EADDRINUSE. That
# combination has twice looked like "the change did not work" when the change was
# fine and the process was stale.
#
# It only ever kills a process it can identify as this portal. Anything else on
# the port is reported, not removed.

set -euo pipefail
cd "$(dirname "$0")"

PORT="${PORT:-8090}"

pids=""
if command -v ss >/dev/null 2>&1; then
  pids=$(ss -ltnp 2>/dev/null | grep ":${PORT} " | grep -o 'pid=[0-9]*' | cut -d= -f2 | sort -u || true)
fi

for pid in $pids; do
  cmd=$(tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null || echo "")
  if [[ "$cmd" == *"node src/index.js"* ]]; then
    echo "stopping previous portal on port $PORT (pid $pid)"
    kill "$pid" 2>/dev/null || true
    for _ in $(seq 1 20); do
      [[ -d "/proc/$pid" ]] || break
      sleep 0.2
    done
  else
    echo "error: port $PORT is held by pid $pid (${cmd:0:60}); refusing to kill it" >&2
    if systemctl --user is-enabled phone-diary-portal.service >/dev/null 2>&1; then
      echo "note: a systemd user unit runs this portal from the deployed environment" >&2
      echo "      (Restart=always, so it reclaims the port). For local work, use" >&2
      echo "      another port: PORT=8091 ./run.sh" >&2
    fi
    exit 1
  fi
done

# A SUPABASE_URL exported in the shell silently points the portal at another project:
# /health still answers 200, pages still render, and only sign-in fails — with "Email
# link is invalid or has expired", because the token was minted by the local stack and
# verified against a different one. `env -u` does not help when the profile re-exports
# it, so inherited values are not read at all. Naming a remote target has to be
# deliberate and uses its own variable.
LOCAL_URL="http://127.0.0.1:54321"
export SUPABASE_URL="${PORTAL_SUPABASE_URL:-$LOCAL_URL}"

# Redirects (magic links, the invite link, post-login) are built from PORTAL_PUBLIC_URL.
# A dev instance on :8091 that still advertises :8090 sends the browser to whatever else
# owns that port — in this project, the systemd unit running the hosted deployment — and
# every link appears broken. Default to this instance; warn when told otherwise.
if [[ -z "${PORTAL_PUBLIC_URL:-}" ]]; then
  export PORTAL_PUBLIC_URL="http://127.0.0.1:${PORT}"
elif [[ "${PORTAL_PUBLIC_URL}" == http://127.0.0.1:* && "${PORTAL_PUBLIC_URL}" != *":${PORT}" ]]; then
  echo "note: PORTAL_PUBLIC_URL=${PORTAL_PUBLIC_URL} but serving on :${PORT} — links will leave this instance" >&2
fi
if [[ -n "${PORTAL_SUPABASE_URL:-}" && "${PORTAL_SUPABASE_URL}" != "$LOCAL_URL" ]]; then
  echo "note: operating against ${PORTAL_SUPABASE_URL}, not the local stack" >&2
fi

# The key must belong to the same project as the URL; a remote URL with a local key
# fails every auth call with an error the pages report as an expired link.
if [[ -n "${PORTAL_SUPABASE_ANON_KEY:-}" ]]; then
  export SUPABASE_ANON_KEY="$PORTAL_SUPABASE_ANON_KEY"
fi
if [[ -z "${SUPABASE_ANON_KEY:-}" ]]; then
  SUPABASE_ANON_KEY=$(cd .. && npx supabase status -o env 2>/dev/null | sed -n 's/^ANON_KEY="\(.*\)"$/\1/p')
  export SUPABASE_ANON_KEY
fi

if [[ -z "${SUPABASE_ANON_KEY:-}" ]]; then
  echo "error: no SUPABASE_ANON_KEY and the local stack is not running" >&2
  exit 1
fi

exec node src/index.js
