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
exec ./gradlew :app:assembleRelease \
  -PpdSupabaseUrl="$PD_SUPABASE_URL" \
  -PpdAnonKey="$PD_SUPABASE_ANON_KEY" \
  --console=plain "$@"
