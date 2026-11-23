#!/usr/bin/env bash
# Every gate the UX review produced, in one command:
#   - pgTAP      the data guarantees behind the sentences the portal shows
#   - portal e2e the portal's own behaviours (sign-in, limits, publish, styles)
#   - first run  the path a parent who has never used it actually walks
#
# Refuses to run against an instance pointed at a non-local database, because these
# tests create accounts and families.
set -uo pipefail
cd "$(dirname "$0")/.."

# The local dev portal, not the systemd unit: the unit serves the hosted project from
# hosted.env, and these tests create accounts and families. Pointing here by default
# meant the gate was really testing whichever process happened to hold 8091.
BASE=${BASE:-http://127.0.0.1:8091}
fail=0

health=$(curl -s "$BASE/health" 2>/dev/null || true)
target=$(python3 -c 'import json,sys;print(json.load(sys.stdin).get("target","unknown"))' <<<"$health" 2>/dev/null || echo unknown)
if [ "$target" != "127.0.0.1" ] && [ "$target" != "localhost" ]; then
  echo "error: $BASE reports target '$target'; start a local portal and pass BASE." >&2
  echo "  (cd portal && PORT=8091 ./run.sh &) ; BASE=http://127.0.0.1:8091 $0" >&2
  exit 1
fi

echo "== pgTAP =="
if ! npx supabase test db 2>&1 | tail -3; then fail=1; fi

echo
echo "== portal e2e =="
if BASE="$BASE" bash portal/test/e2e.sh 2>&1 | tail -2 | grep -q PASS; then
  echo "  PASS  portal e2e"
else
  echo "  FAIL  portal e2e"; fail=1
fi

echo
echo "== first run =="
if BASE="$BASE" bash portal/test/first-run.sh 2>&1 | tail -2 | grep -q "FIRST RUN OK"; then
  echo "  PASS  first run"
else
  echo "  FAIL  first run"; fail=1
fi

echo
[ "$fail" = "0" ] && echo "UX GATES: PASS" || echo "UX GATES: FAIL"
exit "$fail"
