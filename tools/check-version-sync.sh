#!/usr/bin/env bash
# Verify all published version surfaces agree.
set -euo pipefail

repo_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
cd "$repo_root"

versions=$(python3 - <<'PY'
import json
import re
from pathlib import Path

root = Path.cwd()
app = re.search(r'versionName\s*=\s*"([^"]+)"', (root / "android/app/build.gradle.kts").read_text())
portal = json.loads((root / "portal/package.json").read_text())["version"]
lock = json.loads((root / "portal/package-lock.json").read_text())
heading = re.search(r'^## \[([0-9]+\.[0-9]+\.[0-9]+)\]', (root / "CHANGELOG.md").read_text(), re.MULTILINE)
values = [app.group(1) if app else "", portal, lock["version"], lock["packages"][""]["version"], heading.group(1) if heading else ""]
print("\n".join(values))
PY
)

mapfile -t values <<<"$versions"
if (( ${#values[@]} != 5 )); then
  echo "version extraction failed" >&2
  exit 1
fi
for value in "${values[@]}"; do
  if [[ ! "$value" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "invalid version: $value" >&2
    exit 1
  fi
done

for value in "${values[@]}"; do
  if [[ "$value" != "${values[0]}" ]]; then
    printf 'version mismatch: %s != %s\n' "$value" "${values[0]}" >&2
    exit 1
  fi
done
printf 'version sync OK: %s\n' "${values[0]}"
