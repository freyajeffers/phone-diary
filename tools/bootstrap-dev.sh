#!/usr/bin/env bash
# Checks that this machine can build, test and run Phone Diary, and prints the exact
# command for anything missing.
#
# It checks rather than installs. A bootstrap script that quietly runs `apt install`,
# `sdkmanager` and `npm ci` is a script nobody can read the effect of, and half of the
# prerequisites (a JDK, a Docker daemon, an SDK licence) need a decision or a password
# that is the developer's to give. The one exception is `--install`, which runs the
# Android SDK downloads it can run without a prompt.
#
# Usage:
#   tools/bootstrap-dev.sh            # check, print fixes, exit non-zero if anything is missing
#   tools/bootstrap-dev.sh --install  # also accept SDK licences and fetch platform/build-tools
#
# Exit codes: 0 ready, 1 something is missing (the list says what), 2 usage error.
set -uo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"

install=0
case "${1:-}" in
  "") ;;
  --install) install=1 ;;
  -h | --help)
    sed -n '2,15p' "$0" | sed 's/^# \{0,1\}//'
    exit 0
    ;;
  *)
    echo "bootstrap-dev: unknown argument ${1}" >&2
    exit 2
    ;;
esac

missing=0
warned=0

ok() { printf '  ok    %s\n' "$1"; }
bad() {
  printf '  MISS  %s\n' "$1"
  [ -n "${2:-}" ] && printf '        fix: %s\n' "$2"
  missing=$((missing + 1))
}
warn() {
  printf '  warn  %s\n' "$1"
  [ -n "${2:-}" ] && printf '        %s\n' "$2"
  warned=$((warned + 1))
}

echo "phone-diary development environment"

# --- JDK 17 -----------------------------------------------------------------------------
# AGP parses Kotlin badly under newer JDKs and detekt fails with a bare version string, so
# the version is checked rather than the variable trusted (tools/android-env.sh does the
# same for every gate).
jdk17="${PD_JDK17:-/usr/lib/jvm/java-17-openjdk-arm64}"
if [ -x "${JAVA_HOME:-/nonexistent}/bin/java" ] && "${JAVA_HOME}/bin/java" -version 2>&1 | grep -q 'version "17'; then
  ok "JDK 17 at $JAVA_HOME"
elif [ -x "$jdk17/bin/java" ]; then
  ok "JDK 17 at $jdk17 (JAVA_HOME is ${JAVA_HOME:-unset}; the gates switch to this one)"
else
  bad "no JDK 17 found" "install openjdk-17 (Arch: sudo pacman -S jdk17-openjdk; Debian: sudo apt install openjdk-17-jdk)"
fi

# --- Android SDK ------------------------------------------------------------------------
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
platform="$sdk/platforms/android-37.2"
build_tools="$sdk/build-tools/37.0.0"
sdkmanager="$sdk/cmdline-tools/latest/bin/sdkmanager"
if [ -d "$platform" ]; then
  ok "Android platform 37.2 ($platform)"
else
  bad "Android platform 37.2 is not installed under $sdk" \
    "yes | $sdkmanager 'platforms;android-37.2' 'build-tools;37.0.0'"
fi
if [ -d "$build_tools" ]; then
  ok "Android build-tools 37.0.0 ($build_tools)"
else
  bad "Android build-tools 37.0.0 is not installed under $sdk" \
    "yes | $sdkmanager 'build-tools;37.0.0'"
fi

# --- Node and npm -----------------------------------------------------------------------
if command -v node >/dev/null 2>&1; then
  node_major=$(node -p 'process.versions.node.split(".")[0]')
  if [ "$node_major" -ge 22 ]; then
    ok "Node $(node --version)"
  else
    bad "Node $(node --version) is older than 22" "install Node 22 (nvm install 22)"
  fi
else
  bad "node is not on PATH" "install Node 22"
fi
if [ -f node_modules/.bin/supabase ] || [ -d node_modules/supabase ]; then
  ok "Supabase CLI pinned in node_modules (from package.json)"
else
  bad "the pinned Supabase CLI is not installed" "npm ci"
fi
if [ -f portal/node_modules/hono/package.json ]; then
  ok "portal dependencies installed"
else
  bad "portal dependencies are not installed" "cd portal && npm ci"
fi

# --- Docker (the local stack) ------------------------------------------------------------
if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
  ok "Docker daemon reachable"
elif command -v docker >/dev/null 2>&1; then
  bad "Docker is installed but the daemon is not reachable" "start it (systemctl start docker) or add yourself to the docker group"
else
  bad "docker is not installed" "install Docker Engine (the local Supabase stack runs in containers)"
fi

# --- Optional: the policy signing key ----------------------------------------------------
# Without it, everything runs except publishing a policy; tools/dev-seed.sh says so and
# skips the step rather than failing, so this is a warning.
if [ -f "$HOME/.hermes/cache/scratch/pd-signing/pub.pem" ]; then
  ok "policy signing key present (~/.hermes/cache/scratch/pd-signing/pub.pem)"
else
  warn "no policy signing key at ~/.hermes/cache/scratch/pd-signing/pub.pem" \
    "publishing a policy will be skipped; re-derive the public half from POLICY_SIGNING_KEY_PKCS8 in supabase/functions/.env.local"
fi
if [ -f supabase/functions/.env.local ]; then
  ok "Edge Function secrets present (supabase/functions/.env.local)"
else
  warn "supabase/functions/.env.local is absent" "the sign-policy function cannot start until the signing key is supplied"
fi

if [ "$install" -eq 1 ] && [ "$missing" -gt 0 ]; then
  if [ -x "$sdkmanager" ] && { [ ! -d "$platform" ] || [ ! -d "$build_tools" ]; }; then
    echo
    echo "installing the Android SDK packages (licences are accepted non-interactively)"
    yes | "$sdkmanager" --licenses >/dev/null 2>&1 || true
    yes | "$sdkmanager" "platforms;android-37.2" "build-tools;37.0.0" >/dev/null || true
  fi
fi

echo
if [ "$missing" -eq 0 ]; then
  echo "READY — next: npx supabase start && npx supabase db reset && ./tools/dev-seed.sh"
  exit 0
fi
echo "$missing prerequisite(s) missing; $warned warning(s). See CONTRIBUTING.md."
exit 1
