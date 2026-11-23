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
#
# Exits non-zero on any mismatch. Safe to run at any time: it reads files only.
set -uo pipefail

REPO_DIR=${REPO_DIR:-$HOME/Projects/fdroid-repo-public/repo}
# The repository is shared with other apps, each signed by its own key. Comparing
# everything against this keystore reports a different app's valid signature as a
# failure, which is how a gate gets ignored.
PACKAGE=${PACKAGE:-com.jeffers.phonediary}
KEYSTORE=${PD_RELEASE_KEYSTORE:-$HOME/.config/phone-diary/release.p12}
PASSFILE=${PD_RELEASE_ENV:-$HOME/.config/phone-diary/release.env}

fail=0
say() { printf '  %-5s %s\n' "$1" "$2"; }

if ! command -v apksigner >/dev/null || ! command -v aapt >/dev/null; then
  echo "error: apksigner and aapt are needed (Android build-tools on PATH)" >&2
  exit 2
fi

expected=""
if [[ -f "$KEYSTORE" ]]; then
  pass=""
  [[ -f "$PASSFILE" ]] && pass=$(sed -n 's/^PD_RELEASE_KEYSTORE_PASSWORD=//p' "$PASSFILE")
  expected=$(keytool -list -v -keystore "$KEYSTORE" -storepass "$pass" 2>/dev/null |
             sed -n 's/.*SHA256: //p' | head -1 | tr -d ':' | tr 'A-F' 'a-f')
fi
[[ -n "$expected" ]] || { echo "error: no release keystore at $KEYSTORE; nothing to compare against" >&2; exit 2; }
echo "package: $PACKAGE"
echo "expected signer: ${expected:0:16}…  ($(basename "$KEYSTORE"))"

shopt -s nullglob
for apk in "$REPO_DIR"/${PACKAGE}*.apk; do
  name=$(basename "$apk")
  cert=$(apksigner verify --print-certs "$apk" 2>/dev/null |
         sed -n 's/.*SHA-256 digest: //p' | head -1 | tr -d ':' | tr 'A-F' 'a-f')
  badging=$(aapt dump badging "$apk" 2>/dev/null)
  code=$(sed -n "s/^package:.*versionCode='\([0-9]*\)'.*/\1/p" <<<"$badging")
  vname=$(sed -n "s/^package:.*versionName='\([^']*\)'.*/\1/p" <<<"$badging")

  if [[ "$cert" == "$expected" ]]; then
    say ok "$name — release key"
  else
    say FAIL "$name — signer ${cert:0:16}…, not the release key"; fail=1
  fi

  if grep -q "application-debuggable" <<<"$badging"; then
    say FAIL "$name — manifest is debuggable"; fail=1
  fi

  if [[ "$name" == *_"$code".apk ]]; then
    say ok "$name — manifest says $vname ($code)"
  else
    say FAIL "$name — filename disagrees with manifest ($vname / $code)"; fail=1
  fi
done

[[ "$fail" == "0" ]] && echo "PUBLISHED APKS OK" || echo "PUBLISHED APKS FAILED"
exit "$fail"
