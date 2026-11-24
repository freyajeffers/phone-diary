#!/usr/bin/env bash
# Both CI jobs, locally: the portal and database, then Android.
#
# The two halves were separate scripts and only one of them was ever run by hand, so a
# green local run said nothing about half of what a push has to pass. This runs both and
# reports each, then fails if either did.
set -uo pipefail
cd "$(dirname "$0")/.."

fail=0

echo "########## portal and database ##########"
if ./tools/check-ux.sh; then
  echo "PORTAL GATE: PASS"
else
  echo "PORTAL GATE: FAIL" >&2
  fail=1
fi

echo
echo "########## android ##########"
if ./tools/check-android.sh; then
  :
else
  fail=1
fi

echo
if [ "$fail" -eq 0 ]; then
  echo "CI MIRROR: PASS — both jobs, same commands as the workflow"
else
  echo "CI MIRROR: FAIL" >&2
fi
exit "$fail"
