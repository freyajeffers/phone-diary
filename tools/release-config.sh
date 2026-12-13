#!/usr/bin/env bash
# Reading ~/.config/phone-diary/release.env without putting it in the environment.
#
# `set -a; source "$CFG"` is what this replaces (R10-SC-01). Sourcing a file *exports*
# every value it assigns, so the keystore password ends up in the environment of every
# child the script starts — the Gradle daemon that outlives the build, apksigner, the QR
# generator, any shell hook — and there is no way to take it back out of a running process.
#
# The format is parsed instead: `KEY=value`, an optional `export `, one layer of matching
# quotes, last assignment wins. That is the whole of what this file has ever been, and a
# line this function does not understand is simply not a value it returns — which is why
# the caller checks every required name for emptiness rather than trusting the file.
#
# Sourced, never executed.

if [ -n "${_PD_RELEASE_CONFIG:-}" ]; then
  return 0
fi
if [ "${BASH_SOURCE[0]}" = "$0" ]; then
  echo "error: source this file, do not run it." >&2
  exit 1
fi
_PD_RELEASE_CONFIG=1

# pd_config_value <file> <NAME>  -> the value, or empty when the file does not set it.
pd_config_value() {
  local file=$1 name=$2 line value=""
  if [ ! -r "$file" ]; then
    return 1
  fi
  while IFS= read -r line || [ -n "$line" ]; do
    line=${line%$'\r'}
    # Anchored on `NAME=`, so PD_RELEASE_KEYSTORE does not also match
    # PD_RELEASE_KEYSTORE_PASSWORD.
    if [[ $line =~ ^[[:space:]]*(export[[:space:]]+)?${name}=(.*)$ ]]; then
      value=${BASH_REMATCH[2]}
      if [[ $value =~ ^\"(.*)\"$ ]]; then
        value=${BASH_REMATCH[1]}
      elif [[ $value =~ ^\'(.*)\'$ ]]; then
        value=${BASH_REMATCH[1]}
      fi
    fi
  done <"$file"
  printf '%s' "$value"
  return 0
}
