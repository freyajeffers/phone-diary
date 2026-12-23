#!/usr/bin/env bash
# Negative controls for the psql-status check in tools/migrate/run.sh.
#
# The old loop piped psql into tee and tested only the pipeline's status, so a
# test file that failed to execute could still print ALL GREEN. The fixed loop
# captures psql's exit status directly and prints the TAP stream. This test fails
# if the fix is reverted and includes a mutated copy carrying the old masked
# pattern.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
pass=0
fail=0

ok()   { echo "ok   - $1"; pass=$((pass + 1)); }
bad()  { echo "FAIL - $1"; fail=$((fail + 1)); }

has_fixed_status() {
  local file=$1
  grep -Fq 'psql_status=$?' "$file" &&
    ! grep -Fq 'if ! docker exec' "$file" &&
    ! grep -Fq '| tee "$tap"' "$file"
}

if has_fixed_status "$root/tools/migrate/run.sh"; then
  ok "run.sh captures psql's status directly"
else
  bad "run.sh still masks a psql failure in the test pipe"
fi

if grep -Fq '127.0.0.1:${PORT}:5432' "$root/tools/migrate/run.sh"; then
  ok "run.sh binds the throwaway database to loopback"
else
  bad "run.sh publishes the throwaway database beyond loopback"
fi

tmp=$(mktemp)
trap 'rm -f "$tmp"' EXIT
python3 - "$root/tools/migrate/run.sh" "$tmp" <<'PY'
import sys
src = open(sys.argv[1]).read()
old = r"""  set +e
  docker exec -w /work/tests -e PGOPTIONS='-c search_path=public,extensions' -i "$NAME" \
    psql -U postgres -q -v ON_ERROR_STOP=1 -f - < "$f" > "$tap" 2>&1
  psql_status=$?
  set -e
  cat "$tap"
  if (( psql_status != 0 )); then"""
new = """  if ! docker exec -e PGOPTIONS='-c search_path=public,extensions' -i "$NAME" \\
      psql -U postgres -q -v ON_ERROR_STOP=1 -f - < "$f" | tee "$tap"; then"""
if old not in src:
    sys.exit("fixed block not found; run.sh changed unexpectedly")
open(sys.argv[2], "w").write(src.replace(old, new))
PY

if has_fixed_status "$tmp"; then
  bad "negative control: old masked pipe was accepted"
else
  ok "negative control rejects the old masked pipe"
fi

printf '\n%d passed, %d failed\n' "$pass" "$fail"
(( fail == 0 ))