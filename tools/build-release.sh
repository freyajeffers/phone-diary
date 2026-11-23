#!/usr/bin/env bash
# Build the release APK the F-Droid repository publishes (§20).
#
# Everything it needs comes from ~/.config/phone-diary/release.env (mode 0600):
# the signing key, its password, and the Supabase URL and publishable key the
# build embeds. None of it belongs in the repository.
#
#   tools/build-release.sh
#
# The watcher (fdroid-watcher.service) picks the APK out of the build directory,
# hard-links it into the repo, and re-indexes it — no manual copy step.
set -euo pipefail
cd "$(dirname "$0")/.."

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
  --console=plain "$@"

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

echo "verified: $(basename "$APK") signed by the release key and not debuggable"
