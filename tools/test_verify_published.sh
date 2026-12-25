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
verbose=0
for arg in "$@"; do [ "$arg" = "--verbose" ] && verbose=1; done
printf 'Verifies\nNumber of signers: %s\n' "${STUB_SIGNERS:-1}"
i=1
while [ "$i" -le "${STUB_SIGNERS:-1}" ]; do
  digest=$(eval echo \$STUB_SIGNER_$i)
  # The label the real tool prints for a v2/v3-only APK is `V2 Signer:` / `V3.0 Signer:`;
  # `Signer #N:` appears only on a v1 multi-signer archive (R10-SC-02).
  if [ "${STUB_SIGNERS:-1}" = "1" ]; then
    printf 'V2 Signer: certificate SHA-256 digest: %s\n' "$digest"
    printf 'V3.0 Signer: certificate SHA-256 digest: %s\n' "$digest"
    printf 'V3.0 Signer: public key SHA-256 digest: cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc\n'
  else
    printf 'Signer #%s certificate SHA-256 digest: %s\n' "$i" "$digest"
  fi
  i=$((i + 1))
done
# The scheme lines only appear with `--verbose`, exactly as the real tool behaves. A check
# that forgets the flag reads every v3 APK as unsigned, so the stub refuses to hide that.
[ "$verbose" = 1 ] || exit 0
last=""
for last in "$@"; do :; done
code=$(basename "$last" | sed -n 's/.*_\([0-9]\{4,\}\)\.apk$/\1/p')
if [ "$code" = "${STUB_LEGACY_CODE:-0}" ]; then v3=false; else v3="${STUB_V3:-true}"; fi
printf 'Verified using v3 scheme (APK Signature Scheme v3): %s\n' "$v3"
exit 0
EOF
cat >"$work/bin/aapt" <<'EOF'
#!/bin/sh
last=""
for last in "$@"; do :; done
code=$(basename "$last" | sed -n 's/.*_\([0-9]\{4,\}\)\.apk$/\1/p')
printf "package: name='com.jeffers.phonediary' versionCode='${code:-2026121301}' versionName='0.29.0'\n"
[ "${STUB_DEBUGGABLE:-0}" = "1" ] && printf 'application-debuggable\n'
exit 0
EOF
cat >"$work/bin/jarsigner" <<'EOF'
#!/bin/sh
rc=${STUB_JARSIGNER_EXIT:-0}
if [ "$rc" = 0 ]; then echo "jar verified."; fi
exit "$rc"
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
  # The keystore here is a stub whose signer is $REAL; the allowlist is a file, so the
  # fixture writes the one that agrees, and the cases below rewrite it to disagree.
  printf '{"schema": "pd-signing-allowlist-v1", "packages": {"com.jeffers.phonediary": "%s"}}\n' "$REAL" \
    >"$work/allowlist.json"
  export REPO_DIR="$work/repo" FDROID_STAGING_DIR="$work/staging" PD_SIGNING_ALLOWLIST="$work/allowlist.json"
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

# The v3 gate is the updater's gate, so it applies to the newest artifact only:
# an older pre-v3 build in the repository must not fail the release.
setup
cp "$work/repo/com.jeffers.phonediary_2026121301.apk" \
   "$work/repo/com.jeffers.phonediary_2026110101.apk"
export STUB_LEGACY_CODE=2026110101
expect_pass "an older pre-v3 APK does not block the repository"
unset STUB_LEGACY_CODE

# A GitHub-release-watched APK has no staged provenance: the watcher consumes it
# after indexing. The signed index must then carry the exact hash, signer and
# versionCode, and entry.json must attest that index file.
setup
rm -f "$work/staging/"*.provenance.json
apk="$work/repo/com.jeffers.phonediary_2026121301.apk"
sha=$(sha256sum "$apk" | cut -d' ' -f1)
python3 - "$work" "$sha" "$REAL" <<'PY'
import hashlib, json, os, sys, zipfile
work, sha, signer = sys.argv[1], sys.argv[2], sys.argv[3]
apk = os.path.join(work, "repo/com.jeffers.phonediary_2026121301.apk")
index = {"packages": {"com.jeffers.phonediary": {"versions": {sha: {
    "file": {"sha256": sha, "size": os.path.getsize(apk)},
    "manifest": {"versionCode": "2026121301", "signer": {"sha256": [signer]}},
}}}}}
ip = os.path.join(work, "repo/index-v2.json")
with open(ip, "w", encoding="utf-8") as fh:
    fh.write(json.dumps(index))
raw = open(ip, "rb").read()
entry = {"index": {"name": "/index-v2.json", "sha256": hashlib.sha256(raw).hexdigest(),
                   "size": len(raw), "numPackages": 1}}
with zipfile.ZipFile(os.path.join(work, "repo/entry.jar"), "w") as zf:
    zf.writestr("entry.json", json.dumps(entry))
PY
expect_pass "a watched release is verified through the signed index without staged provenance"

# The index path is not tautological: a signed index naming another signer must refuse.
setup
rm -f "$work/staging/"*.provenance.json
apk="$work/repo/com.jeffers.phonediary_2026121301.apk"
sha=$(sha256sum "$apk" | cut -d' ' -f1)
python3 - "$work" "$sha" "$OTHER" <<'PY'
import hashlib, json, os, sys, zipfile
work, sha, signer = sys.argv[1], sys.argv[2], sys.argv[3]
apk = os.path.join(work, "repo/com.jeffers.phonediary_2026121301.apk")
index = {"packages": {"com.jeffers.phonediary": {"versions": {sha: {
    "file": {"sha256": sha, "size": os.path.getsize(apk)},
    "manifest": {"versionCode": "2026121301", "signer": {"sha256": [signer]}},
}}}}}
ip = os.path.join(work, "repo/index-v2.json")
with open(ip, "w", encoding="utf-8") as fh:
    fh.write(json.dumps(index))
raw = open(ip, "rb").read()
entry = {"index": {"name": "/index-v2.json", "sha256": hashlib.sha256(raw).hexdigest(),
                   "size": len(raw), "numPackages": 1}}
with zipfile.ZipFile(os.path.join(work, "repo/entry.jar"), "w") as zf:
    zf.writestr("entry.json", json.dumps(entry))
PY
expect_fail "a signed index naming another signer is refused"

# The keystore is one statement of the signer and the allowlist is the published one; a
# repository signed by a certificate the allowlist does not name must not pass.
setup
printf '{"schema": "pd-signing-allowlist-v1", "packages": {"com.jeffers.phonediary": "%s"}}\n' "$OTHER" \
  >"$work/allowlist.json"
expect_fail "a keystore that is not the allowlisted signer"

setup
rm -f "$work/allowlist.json"
expect_fail "no allowlist to compare the keystore against"

setup
rm -f "$work/repo/entry.jar"
expect_fail "no entry.jar"

setup
STUB_JARSIGNER_EXIT=1 expect_fail "a broken JAR signature"

setup
STUB_SIGNER_1="$OTHER" expect_fail "a signer that is not the release key"

setup
STUB_SIGNERS=2 STUB_SIGNER_2="$OTHER" expect_fail "a second signer"

# The scheme is a published property, not just a build one: a v2-only file in the repository
# is one the phone's updater will refuse to install.
setup
STUB_V3=false expect_fail "a v2-only APK"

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
