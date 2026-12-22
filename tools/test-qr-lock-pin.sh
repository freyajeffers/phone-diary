#!/usr/bin/env bash
# Negative controls for the pinned QR lockfile (R10-SC-01).
#
# The lockfile is what stands between a substituted wheel and the keystore's process
# tree, so the guard that reads its digest has to be proved able to fail. build-release.sh
# is not run here (it builds an APK); the guard is extracted from it, byte for byte, and
# driven over a good lock and a tampered one.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
SCRIPT="$ROOT/.github/workflows/signed-release.yml"
LOCK="$ROOT/tools/requirements-qr.lock"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# The pinned digest in the script and the lockfile on disk must agree: a stale constant is
# a guard that always fails, which someone then deletes.
recorded=$(sed -n 's/^[[:space:]]*PD_QR_LOCK_SHA256=//p' "$SCRIPT" | head -1)
actual=$(sha256sum "$LOCK" | cut -d' ' -f1)
[[ "$recorded" == "$actual" ]] || {
  echo "PD_QR_LOCK_SHA256 is stale: $recorded != $actual" >&2
  exit 1
}

# The guard as it is written in the script (from the constant to the closing `fi`).
guard=$(sed -n '/^[[:space:]]*PD_QR_LOCK_SHA256=/,/^[[:space:]]*fi$/p' "$SCRIPT")
[[ "$guard" == *"sha256sum"* && "$guard" == *"exit 1"* ]] || {
  echo "could not extract the lockfile guard from $SCRIPT" >&2
  exit 1
}

run_guard() { # project-root
  PROJECT_ROOT=$1 bash -c "set -euo pipefail
$guard" >/dev/null 2>&1
}

mkdir -p "$work/good/tools" "$work/bad/tools"
cp "$LOCK" "$work/good/tools/requirements-qr.lock"
# One extra hash is exactly the edit the guard exists for: --require-hashes would accept
# the additional wheel the line names.
{ cat "$LOCK"; printf '    --hash=sha256:%s\n' "$(printf '0%.0s' $(seq 1 64))"; } \
  >"$work/bad/tools/requirements-qr.lock"

run_guard "$work/good" || { echo "the guard refused the real lockfile" >&2; exit 1; }
if run_guard "$work/bad"; then
  echo "expected a tampered lockfile to be rejected" >&2
  exit 1
fi

printf 'qr lock pin tests: PASS\n'
