#!/usr/bin/env bash
# Move a device between the debug and release builds without losing the diary.
#
# Two builds with the same applicationId but different signing keys cannot replace
# each other: Android refuses the update (INSTALL_FAILED_UPDATE_INCOMPATIBLE) and the
# only way forward is an uninstall, which deletes the app's data — including the
# device key and every event not yet synced.
#
# So this script:
#   1. builds the requested type, signing debug with the release key (so the two are
#      interchangeable in place);
#   2. tries an in-place install, which preserves data;
#   3. if the signatures still differ, refuses by default, and only uninstall+install
#      with --allow-uninstall, taking a data backup first when the installed build is
#      debuggable. It never wipes data because a step failed.
#
# Usage:
#   tools/switch-build-type.sh debug|release [--allow-uninstall] [--allow-data-loss]
#
# Environment:
#   ANDROID_SERIAL     device to target (default: adb's only device)
#   PD_RELEASE_KEYSTORE / PD_RELEASE_KEYSTORE_PASSWORD / PD_RELEASE_KEY_ALIAS
#   PD_SUPABASE_URL / PD_SUPABASE_ANON_KEY  baked into the build

set -euo pipefail

TARGET=${1:-}
case "$TARGET" in
  debug|release) ;;
  *) echo "usage: $0 debug|release [--allow-uninstall] [--allow-data-loss]" >&2; exit 2 ;;
esac
shift || true

ALLOW_UNINSTALL=0
ALLOW_DATA_LOSS=0
for arg in "$@"; do
  case "$arg" in
    --allow-uninstall) ALLOW_UNINSTALL=1 ;;
    --allow-data-loss) ALLOW_DATA_LOSS=1 ;;
    *) echo "unknown option: $arg" >&2; exit 2 ;;
  esac
done

cd "$(dirname "$0")/.."
ANDROID_DIR=android
PKG=com.jeffers.phonediary
ADB=(adb)
[[ -n "${ANDROID_SERIAL:-}" ]] && ADB=(adb -s "$ANDROID_SERIAL")

say() { printf '%s\n' "$*"; }
die() { printf 'error: %s\n' "$*" >&2; exit 1; }

command -v adb >/dev/null || die "adb not on PATH"

# ---------------------------------------------------------------- build
if [[ "$TARGET" == debug ]]; then
  # Signing debug with the release key is what makes debug -> release an in-place
  # update. Without it the two builds are strangers to each other.
  export PD_SIGN_DEBUG_WITH_RELEASE=1
  [[ -z "${PD_RELEASE_KEYSTORE:-}" ]] && say "note: PD_RELEASE_KEYSTORE unset; this debug build uses the debug key and will not be interchangeable with a release build"
  TASK=:app:assembleDebug
  APK=android/app/build/outputs/apk/debug/app-debug.apk
else
  [[ -z "${PD_RELEASE_KEYSTORE:-}" ]] && die "PD_RELEASE_KEYSTORE is required to build release"
  TASK=:app:assembleRelease
  APK=$(ls -t android/app/build/outputs/apk/release/*.apk 2>/dev/null | head -1 || true)
fi

say "== building $TARGET =="
( cd "$ANDROID_DIR" && ./gradlew "$TASK" \
    ${PD_SUPABASE_URL:+-PpdSupabaseUrl="$PD_SUPABASE_URL"} \
    ${PD_SUPABASE_ANON_KEY:+-PpdAnonKey="$PD_SUPABASE_ANON_KEY"} \
    --console=plain -q )
[[ "$TARGET" == release ]] && APK=$(ls -t android/app/build/outputs/apk/release/*.apk | head -1)
[[ -f "$APK" ]] || die "expected APK not found: $APK"
say "apk: $APK"

# ------------------------------------------------- signature comparison
apk_cert() {
  local signer
  signer=$(ls "${ANDROID_HOME:-$HOME/Android/Sdk}"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -1 || true)
  if [[ -n "$signer" ]]; then
    # apksigner words this differently per signature scheme ("V2 Signer: certificate
    # SHA-256 digest", "Signer #1 certificate SHA-256 digest"), so match the tail.
    "$signer" verify --print-certs "$1" 2>/dev/null \
      | sed -n 's/.*certificate SHA-256 digest: //p' | head -1
  else
    keytool -printcert -jarfile "$1" 2>/dev/null | sed -n 's/^\s*SHA256: //p' | head -1
  fi
}

# The installed certificate, read the same way as the APK's. dumpsys prints a short
# 8-character hash, which cannot be compared with apksigner's SHA-256 — comparing the
# two would always look like a mismatch and send someone uninstalling for nothing.
installed_cert() {
  local remote tmp
  remote=$("${ADB[@]}" shell pm path "$PKG" 2>/dev/null | sed -n 's/^package://p' | head -1 | tr -d '\r')
  [[ -z "$remote" ]] && return 0
  tmp=$(mktemp --suffix=.apk)
  if "${ADB[@]}" pull "$remote" "$tmp" >/dev/null 2>&1; then
    apk_cert "$tmp"
  else
    echo "unknown (installed APK not readable)"
  fi
  rm -f "$tmp"
}

APK_SHA=$(apk_cert "$APK" || true)
INSTALLED_SHA=$(installed_cert || true)
say "apk signature       : ${APK_SHA:-unknown}"
say "installed signature : ${INSTALLED_SHA:-none (not installed)}"

# ------------------------------------------------------------ install
say "== installing in place (keeps app data) =="
set +e
OUT=$("${ADB[@]}" install --no-streaming -r "$APK" 2>&1)
RC=$?
set -e
printf '%s\n' "$OUT" | tail -2

if [[ $RC -eq 0 ]]; then
  say "done: $TARGET installed, app data preserved"
  exit 0
fi

if ! grep -q "INSTALL_FAILED_UPDATE_INCOMPATIBLE\|signatures do not match" <<<"$OUT"; then
  die "install failed for a different reason; not touching app data"
fi

# -------------------------------------------------- signature mismatch
say ""
say "The installed build and this APK are signed with different keys, so Android"
say "will not replace one with the other. Installing $TARGET means uninstalling the"
say "current build, which deletes the app's database, its device key, and any events"
say "that have not synced yet."

if [[ $ALLOW_UNINSTALL -ne 1 ]]; then
  say ""
  say "Nothing was changed."
  say ""
  say "To keep the data, the new build must be signed by the key the device already"
  say "trusts. Two ways:"
  say "  1. Install a build signed with the installed key — for a debug-key device,"
  say "     run the build WITHOUT PD_SIGN_DEBUG_WITH_RELEASE:"
  say "       tools/switch-build-type.sh ${TARGET}     (with PD_SIGN_DEBUG_WITH_RELEASE unset)"
  say "  2. Change keys once, deliberately:"
  say "       tools/switch-build-type.sh ${TARGET} --allow-uninstall --allow-data-loss"
  say "     (a backup is taken first when the installed build is debuggable)"
  say ""
  say "A device can only change signing keys by uninstalling, so pick the key you"
  say "intend to keep before a phone has a diary worth losing."
  exit 1
fi

BACKUP=""
# A debuggable build can be read with run-as; a release build cannot be read at all
# without root, so say so rather than pretending a backup happened.
if "${ADB[@]}" shell run-as "$PKG" true >/dev/null 2>&1; then
  BACKUP="$PWD/backups/${PKG}-$(date +%Y%m%d%H%M%S).tar"
  mkdir -p "$(dirname "$BACKUP")"
  say "== backing up app data =="
  "${ADB[@]}" shell run-as "$PKG" tar -C "/data/data/$PKG" -cf - . > "$BACKUP"
  if [[ ! -s "$BACKUP" ]]; then
    die "backup produced nothing; refusing to uninstall"
  fi
  say "backup: $BACKUP ($(du -h "$BACKUP" | cut -f1))"
  say "  restore is only possible into a debug build: adb shell run-as $PKG tar -C /data/data/$PKG -xf - < backup"
else
  if [[ $ALLOW_DATA_LOSS -ne 1 ]]; then
    die "the installed build is not debuggable, so no backup is possible. Refusing. Pass --allow-data-loss if losing the diary is intended."
  fi
  say "warning: installed build is not debuggable; no backup possible (continuing because --allow-data-loss was given)"
fi

say "== uninstalling =="
"${ADB[@]}" uninstall "$PKG" >/dev/null
say "== installing $TARGET =="
"${ADB[@]}" install --no-streaming "$APK" | tail -1
say "done. App data was not restored: a $TARGET build starts empty unless you restore a backup into a debug build."
