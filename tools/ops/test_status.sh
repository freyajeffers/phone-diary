#!/usr/bin/env bash
# Behaviour of tools/ops/status.sh against a stubbed psql (R12-SC-08).
#
# The point of the rewrite is the exit status: it used to be derived from the last line of
# merged stdout+stderr, so a warning or a notice could become "the answer". These cases pin
# the new contract — a marker that is asked for on its own, stderr shown but never parsed,
# and an inability to answer reported as an error rather than as zero.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
SCRIPT="$ROOT/tools/ops/status.sh"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/bin"
cat >"$work/bin/psql" <<'EOF'
#!/bin/sh
input=$(cat)
[ -n "${STUB_STDERR:-}" ] && printf '%s\n' "$STUB_STDERR" >&2
[ "${STUB_EXIT:-0}" = "0" ] || exit "${STUB_EXIT}"
case "$input" in
  *critical_open=*) printf '%s\n' "${STUB_MARKER-critical_open=0}" ;;
  *) printf '== the 500 MB budget\n'; printf '10 MB | 500 MB | 2.00\n' ;;
esac
EOF
chmod +x "$work/bin/psql"
export PATH="$work/bin:$PATH"
export DATABASE_URL="postgresql://stub/phone-diary"

run() {
  local label=$1 want=$2
  set +e
  "$SCRIPT" >"$work/out" 2>"$work/err"
  local got=$?
  set -e
  if [ "$got" != "$want" ]; then
    echo "FAIL $label: exit $got, wanted $want" >&2
    sed 's/^/  out: /' "$work/out" >&2
    sed 's/^/  err: /' "$work/err" >&2
    exit 1
  fi
  echo "ok: $label (exit $got)"
}

run "nothing critical" 0

STUB_MARKER=critical_open=0 run "an explicit zero" 0
STUB_MARKER=critical_open=3 run "three critical alerts" 3
STUB_EXIT=2 run "the database could not be read" 2
STUB_MARKER="" run "no marker in the answer" 2
STUB_MARKER="not a number" run "a marker that is not a count" 2

# A warning on stderr with a valid answer must not change the verdict — this is the case
# the old script got wrong.
STUB_MARKER=critical_open=0 STUB_STDERR="WARNING:  there is no transaction in progress" \
  run "a warning on stderr does not become the count" 0

# The read-only transaction and the timeouts are part of the contract with the database.
if ! grep -q 'begin read only;' "$SCRIPT" || ! grep -q 'statement_timeout' "$SCRIPT"; then
  echo "FAIL the read must be read-only and time-bounded" >&2
  exit 1
fi
echo "ok: a read-only, time-bounded query"

printf 'ops status tests: PASS\n'
