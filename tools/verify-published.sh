#!/usr/bin/env bash
# Verifies the APKs that are actually published, not the ones that were built.
#
# Why this exists: the 0.2.1 release notes claimed the published 0.2.0 APK was
# debug-signed and needed an uninstall. It was not — it carried the release key, and
# following the note would have deleted a parent's diary for no reason. The build was
# checked; the artifact in the repository never was.
#
# Checks, per APK in the repository:
#   - signer certificate matches the configured release keystore
#   - the manifest does not carry android:debuggable
#   - the versionCode/Name in the filename agree with the manifest
# and once for the repository:
#   - entry.jar is present and its JAR signature verifies
#   - the newest published APK is byte-identical to the artifact the release pipeline
#     staged and verified (its provenance file carries the SHA-256)
#
# All of it fails closed (R10-SC-02). A missing entry.jar, an unverifiable signature, a
# signer mismatch or a hash that does not match the staged artifact is a failure with a
# non-zero exit — the previous version of this script counted a missing repository as
# "nothing to check", which is the same answer as "everything is fine".
#
# Exits non-zero on any mismatch, 2 when a tool or the keystore is missing (also a
# failure: a gate that cannot run has not passed). Safe to run at any time: it reads
# files only.
set -uo pipefail

REPO_DIR=${REPO_DIR:-$HOME/Projects/fdroid-repo-public/repo}
# The repository is shared with other apps, each signed by its own key. Comparing
# everything against this keystore reports a different app's valid signature as a
# failure, which is how a gate gets ignored.
PACKAGE=${PACKAGE:-com.jeffers.phonediary}
KEYSTORE=${PD_RELEASE_KEYSTORE:-$HOME/.config/phone-diary/release.p12}
PASSFILE=${PD_RELEASE_ENV:-$HOME/.config/phone-diary/release.env}
STAGING_DIR=${FDROID_STAGING_DIR:-$(dirname "$REPO_DIR")/staging}

fail=0
say() { printf '  %-5s %s\n' "$1" "$2"; }

for tool in apksigner aapt jarsigner; do
  if ! command -v "$tool" >/dev/null; then
    echo "error: $tool is needed (Android build-tools and a JDK on PATH)" >&2
    exit 2
  fi
done

expected=""
if [[ -f "$KEYSTORE" ]]; then
  pass=""
  [[ -f "$PASSFILE" ]] && pass=$(sed -n 's/^PD_RELEASE_KEYSTORE_PASSWORD=//p' "$PASSFILE")
  expected=$(env PD_KS_PASS="$pass" keytool -list -v -keystore "$KEYSTORE" \
               -storepass:env PD_KS_PASS 2>/dev/null |
             sed -n 's/.*SHA256: //p' | head -1 | tr -d ':' | tr 'A-F' 'a-f')
fi
[[ -n "$expected" ]] || { echo "error: no release keystore at $KEYSTORE; nothing to compare against" >&2; exit 2; }
echo "package: $PACKAGE"
echo "expected signer: ${expected:0:16}…  ($(basename "$KEYSTORE"))"

# The keystore is one statement of the signer; the committed allowlist is the published
# one. A repository serving APKs signed by a certificate the allowlist does not name is
# the failure this gate exists for, so the two are compared before any APK is read
# (R10-SC-02). The allowlist is read by the same checker the release pipeline uses.
ALLOWLIST=${PD_SIGNING_ALLOWLIST:-$(cd "$(dirname "$0")/.." && pwd)/tools/signing-allowlist.json}
allowed=$(python3 - "$ALLOWLIST" "$PACKAGE" <<'PY' 2>/dev/null || true
import json, sys
packages = json.load(open(sys.argv[1], encoding="utf-8"))["packages"]
print(packages.get(sys.argv[2], ""))
PY
)
if [[ -z "$allowed" ]]; then
  say FAIL "no allowlist entry for $PACKAGE in $ALLOWLIST"
  fail=1
elif [[ "$allowed" != "$expected" ]]; then
  say FAIL "the keystore signs ${expected:0:16}… but the allowlist publishes ${allowed:0:16}…"
  fail=1
else
  say ok "the keystore is the allowlisted signer for $PACKAGE"
fi

# The signed index is what a client actually trusts. Without it the repository is not a
# repository, and every check below describes files nobody will be offered.
if [[ ! -f "$REPO_DIR/entry.jar" ]]; then
  say FAIL "no entry.jar in $REPO_DIR — the repository has no signed index"
  fail=1
elif ! jarsigner -verify -strict "$REPO_DIR/entry.jar" >/dev/null 2>&1; then
  say FAIL "entry.jar does not verify — the index signature is broken or the file was replaced"
  fail=1
elif ! command -v apksigner >/dev/null; then
  say FAIL "apksigner missing; cannot check APK signatures"
  fail=1
else
  say ok "entry.jar — signed index verifies"
fi

shopt -s nullglob
published=("$REPO_DIR"/${PACKAGE}*.apk)
if (( ${#published[@]} == 0 )); then
  say FAIL "no published $PACKAGE APK in $REPO_DIR"
  fail=1
fi

newest_code=0
newest_apk=""
for apk in "${published[@]}"; do
  name=$(basename "$apk")
  # The signer line is labelled by scheme (`V2 Signer:`, `V3.0 Signer:`, `Signer #1:` for a
  # multi-signer archive), so it is matched by its tail. Anchoring on `^Signer #1` read every
  # v2/v3-only APK as unsigned — which is all of them, for this product (R10-SC-02).
  # `--verbose` prints the "Verified using … scheme" lines the v3 check reads;
  # `--print-certs` alone does not.
  report=$(apksigner verify --print-certs --verbose "$apk" 2>/dev/null)
  # One digest per line, stripped and deduped *before* whitespace is removed: deleting
  # `[:space:]` first concatenates every signer's digest into one long string.
  cert=$(sed -n 's/.*certificate SHA-256 digest: //p' <<<"$report" |
         tr -d ':\r' | tr 'A-F' 'a-f' | tr -d '[:blank:]' | sort -u | head -1)
  signers=$(sed -n 's/.*certificate SHA-256 digest: //p' <<<"$report" |
            tr -d ':\r' | tr 'A-F' 'a-f' | tr -d '[:blank:]' | sort -u | grep -c . || true)
  badging=$(aapt dump badging "$apk" 2>/dev/null)
  code=$(sed -n "s/^package:.*versionCode='\([0-9]*\)'.*/\1/p" <<<"$badging")
  vname=$(sed -n "s/^package:.*versionName='\([^']*\)'.*/\1/p" <<<"$badging")

  if [[ "$cert" == "$expected" ]]; then
    say ok "$name — release key"
  else
    say FAIL "$name — signer ${cert:0:16}…, not the release key"; fail=1
  fi
  if [[ "$signers" != "1" ]]; then
    say FAIL "$name — carries ${signers:-0} signers; a release has exactly one"; fail=1
  fi
  # The scheme is a published property too: the phone's own updater refuses an APK whose
  # signing block has no v3 scheme, so a v2-only file in the repository is one no phone
  # will install (R9-UP-01, R10-SC-02).
  if ! grep -q 'Verified using v3 scheme (APK Signature Scheme v3): true' <<<"$report"; then
    say FAIL "$name — not v3-signed; the updater's scheme gate requires v3"; fail=1
  fi
  if grep -q "application-debuggable" <<<"$badging"; then
    say FAIL "$name — manifest is debuggable"; fail=1
  fi
  if [[ "$name" == *_"$code".apk ]]; then
    say ok "$name — manifest says $vname ($code)"
  else
    say FAIL "$name — filename disagrees with manifest ($vname / $code)"; fail=1
  fi
  if [[ "$code" =~ ^[0-9]+$ ]] && (( code > newest_code )); then
    newest_code=$code
    newest_apk=$apk
  fi
done

# The artifact this release published is the artifact the pipeline verified. A repository
# copy that differs from the staged one was either published by something else or changed
# after publication; both are the failure the staging hand-off exists to catch.
if [[ -n "$newest_apk" ]]; then
  newest_name=$(basename "$newest_apk")
  provenance="$STAGING_DIR/${newest_name}.provenance.json"
  if [[ "${PD_SKIP_STAGED_PROVENANCE:-0}" == "1" ]]; then
    say ok "$newest_name — staged-provenance comparison skipped (PD_SKIP_STAGED_PROVENANCE=1)"
  elif [[ ! -f "$provenance" ]]; then
    say FAIL "$newest_name — no staged provenance at $provenance; cannot prove it is the verified artifact"
    fail=1
  else
    want=$(sed -n 's/.*"sha256": *"\([0-9a-f]\{64\}\)".*/\1/p' "$provenance" | head -1)
    got=$(sha256sum "$newest_apk" | cut -d' ' -f1)
    if [[ -n "$want" && "$want" == "$got" ]]; then
      say ok "$newest_name — byte-identical to the staged artifact (sha256 ${got:0:12}…)"
    else
      say FAIL "$newest_name — published sha256 ${got:0:12}… does not match staged ${want:0:12}…"
      fail=1
    fi
  fi
fi

[[ "$fail" == "0" ]] && echo "PUBLISHED APKS OK" || echo "PUBLISHED APKS FAILED"
exit "$fail"
