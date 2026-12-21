#!/usr/bin/env bash
# Build the release APK the F-Droid repository publishes (§20).
#
# Everything it needs comes from ~/.config/phone-diary/release.env (mode 0600): the
# signing key, its password, and the Supabase URL and publishable key the build embeds.
# None of it belongs in the repository, and none of it belongs in this script's
# environment either — see the two rules below.
#
#   tools/build-release.sh
#
# Two rules this script exists to keep (R10-SC-01, R10-SC-02, R12-SC-06):
#
#   1. The keystore password is never in the ambient environment and never on a command
#      line. `set -a; source` (what this used to do) leaves it in the environment of every
#      child: the Gradle daemon that outlives the build, apksigner, the QR generator, any
#      shell hook. `keytool -storepass <value>` puts it in /proc/<pid>/cmdline, which is
#      world-readable on a shared host. So the file is *parsed* rather than sourced, and
#      the password reaches exactly two commands, each through `env` (R12-SC-06).
#
#   2. Nothing is published that this script did not verify, and a failed artifact is not
#      left where a watcher can see it. The APK is checked (signer, debuggable, DPC
#      manifest, version order) while it is still build output, then copied to the
#      post-verification staging directory together with a provenance file. The watcher
#      watches *that* directory and nothing else, so a build that fails a gate here is a
#      build no pipeline will ever publish.
set -euo pipefail
cd "$(dirname "$0")/.."
PROJECT_ROOT=$(pwd)
# Refuse to package uncommitted source. The public watcher must never ingest a dirty build.
# shellcheck disable=SC1091
source "$PROJECT_ROOT/tools/release-guard.sh"
require_clean_release_tree
require_pinned_wrapper

CFG=${PD_RELEASE_ENV:-$HOME/.config/phone-diary/release.env}
if [[ ! -f "$CFG" ]]; then
  echo "error: no release configuration at $CFG" >&2
  echo "  it must define PD_RELEASE_KEYSTORE, PD_RELEASE_KEYSTORE_PASSWORD," >&2
  echo "  PD_SUPABASE_URL and PD_SUPABASE_ANON_KEY" >&2
  exit 1
fi

# Parse, do not source (R10-SC-01): see tools/release-config.sh. Sourcing this file would
# export the keystore password into every child this script starts.
# shellcheck disable=SC1091
source "$PROJECT_ROOT/tools/release-config.sh"
config_value() { pd_config_value "$CFG" "$1"; }

KEYSTORE=$(config_value PD_RELEASE_KEYSTORE)
KEYSTORE_ALIAS=$(config_value PD_RELEASE_KEY_ALIAS)
: "${KEYSTORE_ALIAS:=phonediary}"
BACKEND_URL=$(config_value PD_SUPABASE_URL)
ANON_KEY=$(config_value PD_SUPABASE_ANON_KEY)
# These two were already documented as environment settings; the file is accepted too so
# one place can hold everything a release needs.
PINNED_SIGNING_KEYS=${PD_PINNED_SIGNING_KEYS:-$(config_value PD_PINNED_SIGNING_KEYS)}
PORTAL_URL=${PD_PORTAL_URL:-$(config_value PD_PORTAL_URL)}
KEYSTORE_PASSWORD=$(config_value PD_RELEASE_KEYSTORE_PASSWORD)
# The watcher publishes only what this pipeline stages, and production is the mode in
# which the published identity is enforced: the APK's signer must be the allowlisted
# certificate, not merely the one this host's keystore happens to carry.
PD_ENV_VALUE=${PD_ENV:-}

missing=()
for name in KEYSTORE KEYSTORE_PASSWORD BACKEND_URL ANON_KEY PINNED_SIGNING_KEYS PORTAL_URL; do
  [[ -n "${!name:-}" ]] || missing+=("$name")
done
if (( ${#missing[@]} )); then
  echo "error: $CFG is missing: ${missing[*]}" >&2
  exit 1
fi

validate_pinned_signing_keys() {
  local entry key_id payload pem
  IFS=',' read -r -a entries <<<"$PINNED_SIGNING_KEYS"
  ((${#entries[@]} > 0)) || return 1
  for entry in "${entries[@]}"; do
    key_id=${entry%%:*}
    payload=${entry#*:}
    [[ "$key_id" =~ ^[A-Za-z0-9._-]{1,64}$ && "$payload" != "$entry" ]] || return 1
    pem=$(printf '%s' "$payload" | base64 --decode 2>/dev/null) || return 1
    grep -qF -- '-----BEGIN PUBLIC KEY-----' <<<"$pem" || return 1
    grep -qF -- '-----END PUBLIC KEY-----' <<<"$pem" || return 1
    openssl pkey -pubin -inform PEM -noout -text -in <(printf '%s\n' "$pem") 2>/dev/null |
      grep -qF 'ED25519' || return 1
  done
}
if ! validate_pinned_signing_keys; then
  echo "error: PD_PINNED_SIGNING_KEYS must contain valid Ed25519 public-key PEM entries" >&2
  exit 1
fi
if [[ ! -f "$KEYSTORE" ]]; then
  echo "error: PD_RELEASE_KEYSTORE points at $KEYSTORE, which does not exist" >&2
  exit 1
fi

# The policy signing keys this build pins (R12-A2-02). Without them the app falls back to
# trusting the first policy key it ever sees, which is exactly the substitution the pin
# closes — so a release that carries none is announced in the build log and in the release
# notes rather than shipped as if the control were in place.
#   tools/pinned-signing-keys.sh <key-id> <public-key.pem>
PIN_FLAG=("-PpdPinnedSigningKeys=${PINNED_SIGNING_KEYS}")

# The portal endpoint is required in production so enrollment attestation cannot silently
# downgrade to an unattested path.
PORTAL_FLAG=("-PpdPortalUrl=${PORTAL_URL}")

# The release must never be signed with the debug key: a debug-signed APK that
# reaches a user can never be updated, because Android will not accept a different
# signature later.
export JAVA_HOME=${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk-arm64}
export ANDROID_HOME=${ANDROID_HOME:-$HOME/Android/Sdk}
export ANDROID_SDK_ROOT=$ANDROID_HOME

# The signing material is in the environment of this one command and nowhere else. It is
# not exported, so nothing after this line can read it from `env`.
cd android
env \
  PD_RELEASE_KEYSTORE="$KEYSTORE" \
  PD_RELEASE_KEYSTORE_PASSWORD="$KEYSTORE_PASSWORD" \
  PD_RELEASE_KEY_ALIAS="$KEYSTORE_ALIAS" \
  ./gradlew :app:assembleRelease \
  -PpdSupabaseUrl="$BACKEND_URL" \
  -PpdAnonKey="$ANON_KEY" \
  "${PIN_FLAG[@]+"${PIN_FLAG[@]}"}" \
  "${PORTAL_FLAG[@]+"${PORTAL_FLAG[@]}"}" \
  --console=plain "$@"
assert_release_revision_unchanged

APKSIGNER=$(ls "$ANDROID_HOME"/build-tools/*/apksigner 2>/dev/null | tail -1)
AAPT2=$(ls "$ANDROID_HOME"/build-tools/*/aapt2 2>/dev/null | tail -1)
for tool in "$APKSIGNER" "$AAPT2"; do
  [[ -x "$tool" ]] || { echo "error: no Android build-tools binary at ${tool:-<none>}" >&2; exit 1; }
done

# Reject an artifact instead of leaving it where a pipeline could pick it up (R12-SC-06).
# The build directory is not watched any more, but two independent guards around one
# mistake is the point: a rejected APK moves out of `build/outputs/apk/` entirely.
reject_apk() {
  local apk=$1 reason=$2
  echo "error: $reason" >&2
  local rejected="$PROJECT_ROOT/android/app/build/rejected"
  mkdir -p "$rejected"
  mv -f "$apk" "$rejected/" 2>/dev/null || rm -f "$apk"
  echo "  moved it to $rejected so no pipeline can publish it" >&2
}

# Prove the artifact before the watcher can publish it. The gradle guard above stops a
# keystore-less build, but a guard that only exists in one place is how 0.2.0 shipped
# debug-signed and debuggable: check the bytes, and move them out of the way if they are
# wrong.
APK=$(ls -t app/build/outputs/apk/release/*.apk 2>/dev/null | head -1)
[[ -n "$APK" ]] || { echo "error: no release APK was produced" >&2; exit 1; }

# keytool reads the password from the variable named by -storepass:env, so the value is not
# in this process's argv either (R12-SC-06).
WANT=$(
  env PD_KS_PASS="$KEYSTORE_PASSWORD" \
    keytool -list -v -keystore "$KEYSTORE" -alias "$KEYSTORE_ALIAS" \
      -storepass:env PD_KS_PASS 2>/dev/null |
    sed -n 's/.*SHA256: //p' | head -1 | tr -d ':\n' | tr 'A-F' 'a-f'
)
# `--verbose` is what prints the "Verified using … scheme" lines; `--print-certs` alone
# names the signers and says nothing about the schemes, so a v3 check without it reads
# every release as unsigned.
CERT_REPORT=$("$APKSIGNER" verify --print-certs --verbose "$APK" 2>&1 || true)
# `apksigner` labels the signer by scheme — `V2 Signer:`, `V3.0 Signer:`, or `Signer #1:`
# for a multi-signer archive — so the line is matched by its tail. Anchoring on
# `^Signer #1` read a v2/v3-only APK as unsigned, which would have refused every release
# this repository can actually produce (R10-SC-02). One digest per line, deduped before
# whitespace is stripped: deleting `[:space:]` first concatenates the signers into one
# long string.
GOT=$(sed -n 's/.*certificate SHA-256 digest: //p' <<<"$CERT_REPORT" |
      tr -d ':\r' | tr 'A-F' 'a-f' | tr -d '[:blank:]' | sort -u | head -1)
SIGNERS=$(sed -n 's/.*certificate SHA-256 digest: //p' <<<"$CERT_REPORT" |
          tr -d ':\r' | tr 'A-F' 'a-f' | tr -d '[:blank:]' | sort -u | grep -c . || true)

if [[ -z "$WANT" || "$WANT" != "$GOT" ]]; then
  reject_apk "$APK" "$APK is not signed by $KEYSTORE (expected ${WANT:-<keystore unreadable>}, got ${GOT:-<unsigned>})"
  exit 1
fi
# One signer, and the scheme the phone's own updater requires (R9-UP-01, R10-SC-02). A
# second signer can rotate the certificate the installer accepts, and every phone this app
# supports is API 33+ so v3 is present on all of them.
if [[ "$SIGNERS" != "1" ]]; then
  reject_apk "$APK" "$APK carries $SIGNERS signers; a release has exactly one"
  exit 1
fi
if ! grep -q 'Verified using v3 scheme (APK Signature Scheme v3): true' <<<"$CERT_REPORT"; then
  reject_apk "$APK" "$APK is not v3-signed; the updater's scheme gate expects v3"
  exit 1
fi

if "$AAPT2" dump badging "$APK" 2>/dev/null | grep -q application-debuggable; then
  reject_apk "$APK" "$APK is debuggable; a release build must not be"
  exit 1
fi

# The compiled manifest, not the source tree: the Device Owner contract is a set of
# components the manifest merger has to keep, and `android:testOnly=\"true\"` would make the
# installer refuse the APK on every phone. This is the seven-check form of the gate —
# the same script CI runs with --allow-debug, here with the signing pin enforced.
if ! "$PROJECT_ROOT/tools/verify-dpc-manifest.sh" --apk "$APK"; then
  reject_apk "$APK" "the compiled manifest failed the Device Owner gate"
  exit 1
fi

echo "verified: $(basename "$APK") signed by the release key (v3, one signer) and not debuggable"

# The signer just proved is the keystore's. The allowlist is the published identity, and
# the two are different statements: a keystore that was regenerated, or a build host with
# the wrong p12, passes every check above and ships an app no existing phone can update.
# Production requires them to agree (R10-SC-02); a development host without the published
# key can still build, and says so.
ALLOWLIST_CHECK=("$PROJECT_ROOT/tools/check-signing-allowlist.py")
ALLOWLIST_ARGS=()
if [[ "$PD_ENV_VALUE" == "production" ]]; then
  ALLOWLIST_ARGS+=(--allowlist "$PROJECT_ROOT/tools/signing-allowlist.json")
  if [[ -n "${FDROID_PIN_FILE:-}" ]]; then
    ALLOWLIST_ARGS+=(--pins "$FDROID_PIN_FILE")
  fi
  if ! python3 "${ALLOWLIST_CHECK[@]}" "${ALLOWLIST_ARGS[@]}"; then
    reject_apk "$APK" "the signing allowlist does not hold (see above)"
    exit 1
  fi
  if [[ -n "$GOT" ]] && ! python3 - "$PROJECT_ROOT/tools/signing-allowlist.json" "$GOT" <<'PY'
import json, sys
allowed = json.load(open(sys.argv[1], encoding="utf-8"))["packages"]
raise SystemExit(0 if allowed.get("com.jeffers.phonediary") == sys.argv[2] else 1)
PY
  then
    reject_apk "$APK" "the APK is signed by $GOT, which is not the allowlisted certificate"
    exit 1
  fi
else
  python3 "${ALLOWLIST_CHECK[@]}" >/dev/null ||
    echo "warning: the signing allowlist disagrees with a copy in the tree (PD_ENV is not production)" >&2
fi

# Derive the artifact identity first; the published-versionCode guard needs it.
BADGING=$("$AAPT2" dump badging "$APK")
PACKAGE=$(sed -n "s/^package: name='\\([^']*\\)'.*/\\1/p" <<<"$BADGING" | head -1)
VERSION_CODE=$(sed -n "s/^package:.*versionCode='\\([^']*\\)'.*/\\1/p" <<<"$BADGING" | head -1)
if [[ "$PACKAGE" != "com.jeffers.phonediary" || ! "$VERSION_CODE" =~ ^[0-9]+$ ]]; then
  reject_apk "$APK" "could not derive Phone Diary package/version from $APK"
  exit 1
fi
VERSION_NAME=$(sed -n "s/^package:.*versionName='\\([^']*\\)'.*/\\1/p" <<<"$BADGING" | head -1)
if [[ -z "$VERSION_NAME" ]]; then
  reject_apk "$APK" "could not derive versionName from $APK"
  exit 1
fi

# The counter is a file, and more than one process can build against different
# files. A code at or below the highest published one installs as a downgrade and
# F-Droid offers no update, so refuse before the artifact reaches the repository.
if [[ "${PD_SKIP_VERSION_ORDER:-0}" == "1" ]]; then
  echo "warning: skipping the published-versionCode check (PD_SKIP_VERSION_ORDER=1)" >&2
else
  if ! "$PROJECT_ROOT/tools/check-version-order.sh" \
      "${FDROID_REPO_DIR:-$HOME/Projects/fdroid-repo-public/repo}" \
      "$PACKAGE" "$VERSION_CODE" "$VERSION_NAME"; then
    reject_apk "$APK" "versionCode $VERSION_CODE is not above the published maximum"
    exit 1
  fi
fi

# Keep the checked-in Device Owner QR assets bound to the exact release APK just built.
# The F-Droid watcher publishes this versioned path after the build completes; deriving the
# URL from the APK prevents the README QR from silently lagging behind a new release.
QR_BASE_URL=${PD_DEVICE_OWNER_QR_BASE_URL:-https://fdroid.freyajeffers.rocks/repo}
QR_DOWNLOAD_URL="${QR_BASE_URL%/}/${PACKAGE}_${VERSION_CODE}.apk"

# The QR generator is the only third-party Python that runs during a release, so it runs
# from its own interpreter built from the hash-pinned lockfile, under `env -i`: the process
# that draws the square has no ambient signing secrets at all (R10-SC-01). The pinned signer
# is passed explicitly, so a build signed by any other key cannot produce a square.
if ! command -v uv >/dev/null 2>&1; then
  echo "error: uv is required to build the QR generator's pinned interpreter" >&2
  exit 1
fi
QR_VENV=$(mktemp -d "${TMPDIR:-/tmp}/pd-qr-XXXXXX")
trap 'rm -rf "$QR_VENV"' EXIT
# The lockfile's own digest is pinned here as well as its contents being hash-checked by
# the installer: `--require-hashes` refuses a wheel the lock does not name, but it cannot
# notice the lock itself being edited to name one more. Updating qrcode means updating
# this line in the same commit, which is the review the change needs.
PD_QR_LOCK_SHA256=649cccaa159b38f3032a4d89f62ec54133ff6900259b61a4ed50d8b2831a4ff1
QR_LOCK_ACTUAL=$(sha256sum "$PROJECT_ROOT/tools/requirements-qr.lock" | cut -d' ' -f1)
if [[ "$QR_LOCK_ACTUAL" != "$PD_QR_LOCK_SHA256" ]]; then
  echo "error: tools/requirements-qr.lock is not the pinned lockfile" >&2
  echo "  expected $PD_QR_LOCK_SHA256" >&2
  echo "  actual   $QR_LOCK_ACTUAL" >&2
  echo "  refusing to install QR dependencies from a lockfile nobody reviewed" >&2
  exit 1
fi
uv venv --quiet --python python3 "$QR_VENV/venv" >/dev/null
uv pip install --quiet --require-hashes --no-deps \
  --python "$QR_VENV/venv/bin/python" \
  -r "$PROJECT_ROOT/tools/requirements-qr.lock" >/dev/null
env -i \
  PATH=/usr/bin:/bin \
  PINNED_SIGNER_SHA256="$WANT" \
  "$QR_VENV/venv/bin/python" "$PROJECT_ROOT/tools/generate_device_owner_qr.py" \
  --apk "$APK" \
  --download-url "$QR_DOWNLOAD_URL" \
  --output-dir "$PROJECT_ROOT/docs/assets/device-owner" \
  --pinned-signer-sha256 "$WANT"

echo "verified: Device Owner QR assets regenerated for $PACKAGE version code $VERSION_CODE"

# Hand the artifact to the watcher. Staging is the only directory it watches, and this is
# the only writer: the provenance file says what was checked, and the watcher re-derives
# every field from the bytes it is about to publish rather than trusting this file.
STAGING_DIR=${FDROID_STAGING_DIR:-$HOME/Projects/fdroid-repo-public/staging}
STAGED="$STAGING_DIR/${PACKAGE}_${VERSION_CODE}.apk"
APK_SHA256=$(sha256sum "$APK" | cut -d' ' -f1)
mkdir -p "$STAGING_DIR"
chmod 700 "$STAGING_DIR"
install -m 0644 "$APK" "$STAGED.tmp"
mv -f "$STAGED.tmp" "$STAGED"
cat >"$STAGED.provenance.json" <<JSON
{
  "package": "$PACKAGE",
  "versionCode": $VERSION_CODE,
  "versionName": "$VERSION_NAME",
  "sha256": "$APK_SHA256",
  "signerSha256": "$GOT",
  "signatureScheme": "v3",
  "signers": $SIGNERS,
  "builtFrom": "$RELEASE_REVISION",
  "tool": "tools/build-release.sh"
}
JSON
chmod 0644 "$STAGED.provenance.json"
echo "staged: $STAGED (sha256 ${APK_SHA256:0:12}…) — fdroid-watcher publishes only from $STAGING_DIR"
