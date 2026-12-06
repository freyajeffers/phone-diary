#!/usr/bin/env bash
# The one place that decides which Java and which SDK a Gradle run uses.
#
# Sourced, not executed: `tools/check-android.sh` (the whole Android gate) and
# `tools/check-ci.sh` (the Stage 1A semantics contract on its own) both need the same
# answer, and a second copy of this preflight is how the two start disagreeing about which
# JDK compiled the app.
#
# Why it matters: the host profile exports JAVA_HOME=25, and `${JAVA_HOME:-17}` happily
# uses it — AGP parses Kotlin badly under 25 and detekt fails with a bare "25.0.5.1" that
# reads like a version mismatch. The version is verified rather than the variable trusted.
# PD_ALLOW_ANY_JDK=1 skips the check for someone deliberately testing a newer JDK.

if [ -n "${_PD_ANDROID_ENV:-}" ]; then
  return 0
fi
if [ "${BASH_SOURCE[0]}" = "$0" ]; then
  echo "error: source this file, do not run it — it exports JAVA_HOME and ANDROID_HOME." >&2
  exit 1
fi
_PD_ANDROID_ENV=1

JDK17=/usr/lib/jvm/java-17-openjdk-arm64
java_major() { "${1}/bin/java" -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -1; }
if [ "${PD_ALLOW_ANY_JDK:-0}" != "1" ]; then
  if [ "$(java_major "${JAVA_HOME:-}")" != "17" ]; then
    if [ -x "$JDK17/bin/java" ]; then
      [ -n "${JAVA_HOME:-}" ] && echo "note: JAVA_HOME=${JAVA_HOME} is not 17; using $JDK17" >&2
      export JAVA_HOME="$JDK17"
    else
      echo "error: no JDK 17 found; detekt and AGP both need it (set PD_ALLOW_ANY_JDK=1 to try anyway)." >&2
      exit 1
    fi
  fi
fi

export ANDROID_HOME=${ANDROID_HOME:-$HOME/Android/Sdk}
export ANDROID_SDK_ROOT=${ANDROID_SDK_ROOT:-$ANDROID_HOME}

if [ ! -x "$JAVA_HOME/bin/java" ]; then
  echo "error: JAVA_HOME=$JAVA_HOME has no java binary." >&2
  echo "  AGP needs JDK 17; the host default (25) fails to parse Kotlin." >&2
  exit 1
fi
if [ ! -d "$ANDROID_HOME/platforms" ]; then
  echo "error: ANDROID_HOME=$ANDROID_HOME has no platforms directory." >&2
  exit 1
fi
