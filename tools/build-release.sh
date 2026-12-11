#!/usr/bin/env bash
# Build the release APK the F-Droid repository publishes (§20).
#
# Everything it needs comes from ~/.config/phone-diary/release.env (mode 0600):
# the signing key, its password, and the Supabase URL and publishable key the
# build embeds. None of it belongs in the repository.
#
#   tools/build-release.sh
#
# The watcher (fdroid-watcher.service) copies the verified APK into the repo
# atomically and re-indexes it — no manual copy step.
set -euo pipefail
cd "$(dirname "$0")/.."
PROJECT_ROOT=$(pwd)
# Refuse to package uncommitted source. The public watcher must never ingest a dirty build.
# shellcheck disable=SC1091
source "$PROJECT_ROOT/tools/release-guard.sh"
require_clean_release_tree

CFG=${PD_RELEASE_ENV:-$HOME/.config/phone-diary/release.env}
if [[ ! -f "$CFG" ]]; then
  echo "error: no release configuration at $CFG" >&2
  echo "  it must define PD_RELEASE_KEYSTORE, PD_RELEASE_KEYSTORE_PASSWORD," >&2
  echo "  PD_SUPABASE_URL and PD_SUPABASE_ANON_KEY" >&2
  exit 1
fi

set -a
# shellcheck disable=SC1090
source "$CFG"
set +a

missing=()
for v in PD_RELEASE_KEYSTORE PD_RELEASE_KEYSTORE_PASSWORD PD_SUPABASE_URL PD_SUPABASE_ANON_KEY; do
  [[ -n "${!v:-}" ]] || missing+=("$v")
done
if (( ${#missing[@]} )); then
  echo "error: $CFG is missing: ${missing[*]}" >&2
  exit 1
fi

# The policy signing keys this build pins (R12-A2-02). Without them the app falls back to
# trusting the first policy key it ever sees, which is exactly the substitution the pin
# closes — so a release that carries none is announced in the build log and in the release
# notes rather than shipped as if the control were in place.
#   tools/pinned-signing-keys.sh <key-id> <public-key.pem>
PIN_FLAG=()
if [[ -n "${PD_PINNED_SIGNING_KEYS:-}" ]]; then
  PIN_FLAG+=("-PpdPinnedSigningKeys=${PD_PINNED_SIGNING_KEYS}")
else
  echo "warning: PD_PINNED_SIGNING_KEYS is unset — this release trusts the first policy" >&2
  echo "         signing key it sees instead of refusing a key it was not built with." >&2
  echo "         Set it from tools/pinned-signing-keys.sh to pin the key." >&2
fi

# The portal address the build embeds. Two things read it: key attestation (§19.3), which a
# phone skips when it is blank, and the zero-touch square's portal pin (R12-A1-03), which
# falls back to a shape check when it is blank. Neither is a reason to ship it empty.
PORTAL_FLAG=()
if [[ -n "${PD_PORTAL_URL:-}" ]]; then
  PORTAL_FLAG+=("-PpdPortalUrl=${PD_PORTAL_URL}")
else
  echo "warning: PD_PORTAL_URL is unset — this release will attest nothing and its" >&2
  echo "         provisioning square pins only the backend address." >&2
fi

# The release must never be signed with the debug key: a debug-signed APK that
# reaches a user can never be updated, because Android will not accept a different
# signature later.
export JAVA_HOME=${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk-arm64}
export ANDROID_HOME=${ANDROID_HOME:-$HOME/Android/Sdk}
export ANDROID_SDK_ROOT=$ANDROID_HOME

cd android
./gradlew :app:assembleRelease \
  -PpdSupabaseUrl="$PD_SUPABASE_URL" \
  -PpdAnonKey="$PD_SUPABASE_ANON_KEY" \
  "${PIN_FLAG[@]+"${PIN_FLAG[@]}"}" \
  "${PORTAL_FLAG[@]+"${PORTAL_FLAG[@]}"}" \
  --console=plain "$@"
assert_release_revision_unchanged

# Prove the artifact before the watcher can publish it. The gradle guard above stops a
# keystore-less build, but a guard that only exists in one place is how 0.2.0 shipped
# debug-signed and debuggable: check the bytes, and delete them if they are wrong.
APK=$(ls -t app/build/outputs/apk/release/*.apk 2>/dev/null | head -1)
[[ -n "$APK" ]] || { echo "error: no release APK was produced" >&2; exit 1; }

APKSIGNER=$(ls "$ANDROID_HOME"/build-tools/*/apksigner 2>/dev/null | tail -1)
AAPT2=$(ls "$ANDROID_HOME"/build-tools/*/aapt2 2>/dev/null | tail -1)
WANT=$(keytool -list -v -keystore "$PD_RELEASE_KEYSTORE" \
        -storepass "$PD_RELEASE_KEYSTORE_PASSWORD" 2>/dev/null |
       sed -n 's/.*SHA256: //p' | head -1 | tr -d ':\n' | tr 'A-F' 'a-f')
GOT=$("$APKSIGNER" verify --print-certs "$APK" 2>/dev/null |
      sed -n 's/.*SHA-256 digest: //p' | head -1 | tr -d ':\n' | tr 'A-F' 'a-f')

if [[ -z "$WANT" || "$WANT" != "$GOT" ]]; then
  echo "error: $APK is not signed by $PD_RELEASE_KEYSTORE" >&2
  echo "  expected ${WANT:-<keystore unreadable>}, got ${GOT:-<unsigned>}" >&2
  rm -f "$APK"
  echo "  deleted it so the repository cannot pick it up" >&2
  exit 1
fi

if "$AAPT2" dump badging "$APK" 2>/dev/null | grep -q application-debuggable; then
  echo "error: $APK is debuggable; a release build must not be" >&2
  rm -f "$APK"
  exit 1
fi

# The compiled manifest, not the source tree: the Device Owner contract is a set of
# components the manifest merger has to keep, and `android:testOnly="true"` would make the
# installer refuse the APK on every phone. This is the seven-check form of the gate —
# the same script CI runs with --allow-debug, here with the signing pin enforced.
"$PROJECT_ROOT/tools/verify-dpc-manifest.sh" --apk "$APK" || {
  echo "  (the APK was left in place so the failure can be inspected)" >&2
  exit 1
}

echo "verified: $(basename "$APK") signed by the release key and not debuggable"

# Derive the artifact identity first; the published-versionCode guard needs it.
BADGING=$("$AAPT2" dump badging "$APK")
PACKAGE=$(sed -n "s/^package: name='\\([^']*\\)'.*/\\1/p" <<<"$BADGING" | head -1)
VERSION_CODE=$(sed -n "s/^package:.*versionCode='\\([^']*\\)'.*/\\1/p" <<<"$BADGING" | head -1)
if [[ "$PACKAGE" != "com.jeffers.phonediary" || ! "$VERSION_CODE" =~ ^[0-9]+$ ]]; then
  echo "error: could not derive Phone Diary package/version from $APK" >&2
  exit 1
fi
VERSION_NAME=$(sed -n "s/^package:.*versionName='\\([^']*\\)'.*/\\1/p" <<<"$BADGING" | head -1)
if [[ -z "$VERSION_NAME" ]]; then
  echo "error: could not derive versionName from $APK" >&2
  exit 1
fi

# The counter is a file, and more than one process can build against different
# files. A code at or below the highest published one installs as a downgrade and
# F-Droid offers no update, so refuse before the artifact reaches the repository.
if [[ "${PD_SKIP_VERSION_ORDER:-0}" == "1" ]]; then
  echo "warning: skipping the published-versionCode check (PD_SKIP_VERSION_ORDER=1)" >&2
else
  "$PROJECT_ROOT/tools/check-version-order.sh" \
    "${FDROID_REPO_DIR:-$HOME/Projects/fdroid-repo-public/repo}" \
    "$PACKAGE" "$VERSION_CODE" "$VERSION_NAME"
fi

# Keep the checked-in Device Owner QR assets bound to the exact release APK just built.
# The F-Droid watcher publishes this versioned path after the build completes; deriving the
# URL from the APK prevents the README QR from silently lagging behind a new release.
QR_BASE_URL=${PD_DEVICE_OWNER_QR_BASE_URL:-https://fdroid.freyajeffers.rocks/repo}
QR_DOWNLOAD_URL="${QR_BASE_URL%/}/${PACKAGE}_${VERSION_CODE}.apk"
if command -v uv >/dev/null 2>&1; then
  uv run --with 'qrcode>=7.4,<9' "$PROJECT_ROOT/tools/generate_device_owner_qr.py" \
    --apk "$APK" \
    --download-url "$QR_DOWNLOAD_URL" \
    --output-dir "$PROJECT_ROOT/docs/assets/device-owner"
else
  python3 "$PROJECT_ROOT/tools/generate_device_owner_qr.py" \
    --apk "$APK" \
    --download-url "$QR_DOWNLOAD_URL" \
    --output-dir "$PROJECT_ROOT/docs/assets/device-owner"
fi

echo "verified: Device Owner QR assets regenerated for $PACKAGE version code $VERSION_CODE"
