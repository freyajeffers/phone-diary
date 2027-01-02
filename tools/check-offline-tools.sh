#!/usr/bin/env bash
# Shared runner for fast offline checks under tools/.
#
# Both .github/workflows/ci.yml (deploy job) and tools/check-ci.sh call this
# script so local verification and pull request CI execute the same set of
# offline checks from a single source of truth. No secrets, network calls, or
# extra package installations are required.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
cd "$here/.."

fail=0
passed=0
failed=0

run_check() {
  local label="$1"
  shift
  echo "==> $label"
  if "$@"; then
    echo "PASS: $label"
    passed=$((passed + 1))
  else
    echo "FAIL: $label" >&2
    failed=$((failed + 1))
    fail=1
  fi
}

run_check "Attestation verifier tests" node --test tools/attest/verify.test.mjs
run_check "Backup runner & sentinel tests" python3 tools/backup/test_run_backup.py
run_check "Version sync check" bash tools/check-version-sync.sh
run_check "Accessibility config contract" bash tools/test-a11y-config.sh
run_check "Migrate runner status tests" bash tools/test-migrate-run-status.sh
run_check "Migration version tests" bash tools/test-migration-versions.sh
run_check "Pinned signing keys tests" bash tools/test-pinned-signing-keys.sh
run_check "RPC catalog tests" bash tools/test-rpc-catalog.sh
run_check "F-Droid next versionCode tests" python3 tools/test_fdroid_next_version_code.py
run_check "Release audit negative controls" python3 tools/test_release_audit.py
run_check "Witness integration DevTools retry tests" python3 tools/verify/test_integration_run.py
run_check "CodeQL SARIF alert-threshold tests" python3 tools/test_check_codeql_sarif.py

echo
if [ "$fail" -eq 0 ]; then
  echo "OFFLINE TOOLS ($passed passed, $failed failed): PASS"
else
  echo "OFFLINE TOOLS ($passed passed, $failed failed): FAIL" >&2
fi
exit "$fail"
