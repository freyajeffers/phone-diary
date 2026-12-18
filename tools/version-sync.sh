#!/usr/bin/env bash
# Keep Android, portal, lockfile, and changelog versions aligned.
set -euo pipefail

repo_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
cd "$repo_root"

latest_tag=$(git tag --list 'v[0-9]*' --sort=-version:refname | head -n1)
if [[ -z "$latest_tag" ]]; then
  latest_tag="v0.0.0"
fi
latest_version=${latest_tag#v}

version=${1:-}
if [[ -z "$version" ]]; then
  current_version=$(python3 - <<'PY'
import re
from pathlib import Path
text = Path("android/app/build.gradle.kts").read_text()
match = re.search(r'versionName\s*=\s*"([^"]+)"', text)
print(match.group(1) if match else "")
PY
)
  # Preserve an unreleased minor/major already present in the worktree; otherwise
  # advance the patch component of the latest tag.
  if [[ -n "$current_version" && "$current_version" != "$latest_version" && \
        "$(printf '%s\n' "$latest_version" "$current_version" | sort -V | tail -n1)" == "$current_version" ]]; then
    base_version="$current_version"
  else
    base_version="$latest_version"
  fi
  IFS=. read -r major minor patch <<<"$base_version"
  version="$major.$minor.$((patch + 1))"
fi

if [[ ! "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
  echo "invalid semantic version: $version" >&2
  exit 2
fi

VERSION="$version" python3 - <<'PY'
import json
import os
import re
from pathlib import Path

version = os.environ["VERSION"]
root = Path.cwd()

text_path = root / "android/app/build.gradle.kts"
text = text_path.read_text()
text, count = re.subn(r'(versionName\s*=\s*)"[^"]+"', rf'\1"{version}"', text, count=1)
if count != 1:
    raise SystemExit(f"could not update {text_path}")
text_path.write_text(text)

for name in ("portal/package.json", "portal/package-lock.json"):
    path = root / name
    text = path.read_text()
    text, count = re.subn(r'("version"\s*:\s*)"[^"]+"', rf'\1"{version}"', text, count=2 if name.endswith("package-lock.json") else 1)
    if count != (2 if name.endswith("package-lock.json") else 1):
        raise SystemExit(f"could not update {path}")
    path.write_text(text)

changelog = root / "CHANGELOG.md"
text = changelog.read_text()
text, count = re.subn(r'^## \[[0-9]+\.[0-9]+\.[0-9]+\]', f'## [{version}]', text, count=1, flags=re.MULTILINE)
if count != 1:
    raise SystemExit(f"could not update {changelog}")
changelog.write_text(text)
PY

"$repo_root/tools/check-version-sync.sh"
printf 'synchronized version %s (latest tag %s)\n' "$version" "$latest_tag"
