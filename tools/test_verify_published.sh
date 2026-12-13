#!/usr/bin/env bash
# Negative controls for tools/verify-published.sh (R10-SC-02).
#
# The gate exists because a published APK is the one nobody re-checks. A gate that only
# ever says "PUBLISHED APKS OK" is the same as no gate, so every refusal it claims is
# exercised here against stubbed Android tools and a fake repository: a missing signed
# index, a broken JAR signature, a signer that is not the release key, a second signer, a
# debuggable manifest, and a published file that is not the one the pipeline staged.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
SCRIPT="$ROOT/tools/verify-published.sh"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

REAL="$(printf 'aa%.0s' $(seq 1 32))"
OTHER="$(printf 'bb%.0s' $(seq 1 32))"
COLOURED="AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA"

mkdir -p "$work/bin"
cat >"$work/bin/keytool" <<EOF
#!/bin/sh
printf 'Certificate fingerprints:\n\t SHA256: %s\n' "$COLOURED"
EOF
cat >"$work/bin/apksigner" <<'EOF'
#!/bin/sh
printf 'Verifies\nVerified using v3 scheme (APK Signature Scheme v3): true\n'
i=1
while [ "$i" -le "${STUB_SIGNERS:-1}" ]; do
  printf 'Signer #%s certificate SHA-256 digest: %s\n' "$i" "$(eval echo \$STUB_SIGNER_$i)"
  i=$((i + 1))
done
EOF
cat >"$work/bin/aapt" <<'EOF'
#!/bin/sh
printf "package: name='com.jeffers.phonediary' versionCode='2026121301' versionName='0.29.0'\n"
[ "${STUB_DEBUGGABLE:-0}" = "1" ] && printf 'application-debuggable\n'
exit 0
EOF
cat >"$work/bin/jarsigner" <<'EOF'
#!/bin/sh
exit "${STUB_JARSIGNER_EXIT:-0}"
EOF
chmod +x "$work/bin/"*

export PATH="$work/bin:$PATH"
export STUB_SIGNER_1="$REAL" STUB_SIGNERS=1
export PD_RELEASE_KEYSTORE="$work/release.p12" PD_RELEASE_ENV="$work/release.env"
: >"$PD_RELEASE_KEYSTORE"
printf 'PD_RELEASE_KEYSTORE_PASSWORD=not-a-secret\n' >"$PD_RELEASE_ENV"

setup() {
  rm -rf "$work/repo" "$work/staging"
  mkdir -p "$work/repo" "$work/staging"
  : >"$work/repo/entry.jar"
  printf 'apk-bytes\n' >"$work/repo/com.jeffers.phonediary_2026121301.apk"
  printf '{"sha256": "%s"}\n' "$(sha256sum "$work/repo/com.jeffers.phonediary_2026121301.apk" | cut -d' ' -f1)" \
    >"$work/staging/com.jeffers.phonediary_2026121301.apk.provenance.json"
  export REPO_DIR="$work/repo" FDROID_STAGING_DIR="$work/staging"
  unset PD_SKIP_STAGED_PROVENANCE
}

expect_pass() {
  local label=$1
  if ! bash "$SCRIPT" >"$work/out" 2>&1; then
    echo "expected PASS: $label" >&2
    cat "$work/out" >&2
    exit 1
  fi
  echo "ok: $label"
}

expect_fail() {
  local label=$1
  if bash "$SCRIPT" >"$work/out" 2>&1; then
    echo "expected FAIL: $label" >&2
    cat "$work/out" >&2
    exit 1
  fi
  echo "ok (refused): $label"
}

setup
expect_pass "a verified repository"

setup
rm -f "$work/repo/entry.jar"
expect_fail "no entry.jar"

setup
STUB_JARSIGNER_EXIT=1 expect_fail "a broken JAR signature"

setup
STUB_SIGNER_1="$OTHER" expect_fail "a signer that is not the release key"

setup
STUB_SIGNERS=2 STUB_SIGNER_2="$OTHER" expect_fail "a second signer"

setup
STUB_DEBUGGABLE=1 expect_fail "a debuggable manifest"

setup
printf 'different-bytes\n' >>"$work/repo/com.jeffers.phonediary_2026121301.apk"
expect_fail "a published APK that is not the staged one"

setup
rm -f "$work/staging/"*.provenance.json
expect_fail "no staged provenance to compare against"

setup
rm -f "$work/repo/"*.apk
expect_fail "an empty repository"

setup
export PD_SKIP_STAGED_PROVENANCE=1
rm -f "$work/staging/"*.provenance.json
expect_pass "the staged comparison may be skipped explicitly"

printf 'verify-published tests: PASS\n'
