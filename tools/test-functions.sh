#!/usr/bin/env bash
# Runs the JavaScript/TypeScript-side tests for the Edge Functions.
#
#   tools/test-functions.sh
#
# Deno is not required: the modules are plain ESM with JSDoc types and run under Node,
# and the sign-policy handler (TypeScript) is bundled with esbuild for the same Node
# tests. The SQL suites are separate — `npx supabase test db`.

set -euo pipefail
cd "$(dirname "$0")/.."

EXECUTED_SUITES=()

run_node_suite() {
  local suite="$1"
  EXECUTED_SUITES+=("$suite")
  node "$suite"
}

run_node_test_suite() {
  local suite="$1"
  EXECUTED_SUITES+=("$suite")
  node --test "$suite"
}

echo "== Edge Function route-prefix table =="
node tools/verify-edge-function-routes.mjs --self-test

echo "== CORS policy tests =="
run_node_suite supabase/functions/_shared/cors_test.mjs

echo
echo "== RFC 8291 known-answer test =="
run_node_suite supabase/functions/_shared/webpush_test.mjs

echo
echo "== SSRF endpoint policy tests =="
run_node_suite supabase/functions/_shared/ssrf_test.mjs

echo

echo "== delivery test (injected fetch) =="
run_node_suite supabase/functions/_shared/deliver_test.mjs

echo

echo "== parent push copy (calm, deep-linked, 3072-byte budget) =="
run_node_suite supabase/functions/_shared/notify-push-copy.test.mjs

echo
echo "== W01-10B acceptance: copy parity, budget, deep links, wake, validation order =="
run_node_test_suite supabase/functions/notify-push/notify-push-copy.test.mjs

echo

echo "== push outcome persistence tests =="
run_node_suite supabase/functions/notify-push/dispatch.test.mjs

echo
echo "== who may call notify-push (service key or host webhook secret) =="
run_node_test_suite supabase/functions/notify-push/auth.test.mjs

echo
echo "== notify-push screenshot deletion queue draining =="
run_node_test_suite supabase/functions/notify-push/screenshots.test.mjs

echo
echo "== the vendored PostgREST client (no CDN module at runtime) =="
run_node_test_suite supabase/functions/_shared/postgrest_test.mjs

echo
echo "== sign-policy's request vocabulary =="
run_node_test_suite supabase/functions/sign-policy/operations_test.mjs

echo
echo "== the signed envelope: JCS, domain tags and the v1/v2 decision =="
run_node_test_suite supabase/functions/sign-policy/envelope_test.mjs

echo
echo "== 2-of-2 parent co-signatures (WebAuthn ES256 and offline Ed25519) =="
run_node_test_suite supabase/functions/sign-policy/cosign_test.mjs

echo
echo "== the six-word slow-KDF Operation SAS (W12-02G) =="
run_node_test_suite supabase/functions/sign-policy/operation_sas_test.mjs

echo
echo "== signing boundary =="
run_node_test_suite supabase/functions/sign-policy/crypto_test.mjs

echo
echo "== bounded request bodies (R5-04) =="
run_node_test_suite supabase/functions/_shared/request_body.test.mjs

echo
echo "== HTTP error mapping =="
run_node_test_suite supabase/functions/sign-policy/contract_test.mjs

echo
echo "== sign-policy handler: the prepared canonical a parent co-signed, beside the v2 envelope =="
run_node_test_suite supabase/functions/sign-policy/index_test.mjs

echo
echo "== hardware-key device-session signature verification =="
run_node_test_suite supabase/functions/device-session/crypto_test.mjs

echo
echo "== Edge Function test-file completeness =="
discovered_suites=()
while IFS= read -r path; do
  [ -n "$path" ] && discovered_suites+=("$path")
done < <(git ls-files 'supabase/functions/*test*.mjs' | sort)

if [ "${#discovered_suites[@]}" -eq 0 ]; then
  echo "FAIL: no tracked *test*.mjs files discovered under supabase/functions/" >&2
  exit 1
fi

missing_suites=()
for suite in "${discovered_suites[@]}"; do
  found=0
  for executed in "${EXECUTED_SUITES[@]}"; do
    if [ "$executed" = "$suite" ]; then
      found=1
      break
    fi
  done
  if [ "$found" -eq 0 ]; then
    missing_suites+=("$suite")
  fi
done

if [ "${#missing_suites[@]}" -gt 0 ]; then
  echo "FAIL: tracked Edge Function test file(s) omitted from tools/test-functions.sh:" >&2
  printf '  - %s\n' "${missing_suites[@]}" >&2
  exit 1
fi
echo "PASS: all ${#discovered_suites[@]} tracked supabase/functions/*test*.mjs suites executed"

echo
echo "== no remote module imports under supabase/functions (R10-SC-04) =="
if grep -rnE 'https?://(esm\.sh|deno\.land|cdn\.)' supabase/functions/; then
  echo "FAIL: a remote module import is still present" >&2
  exit 1
fi
echo "PASS: zero remote module imports"
