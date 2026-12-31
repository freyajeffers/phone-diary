#!/usr/bin/env bash
# Static contract tests for the accessibility command and Compose profile.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
cd "$here/.."

python3 - <<'PY'
import json
from pathlib import Path

config = json.loads(Path("portal/test/a11y/pa11y.config.json").read_text())
assert config["standard"] == "WCAG2AA"
assert config["runners"] == ["axe"]
assert config["ignore"] == []

compose = Path("compose.a11y.yml").read_text()
for needle in (
    "profiles: [a11y]",
    "command: [\"node\", \"src/index.js\"]",
    "healthcheck:",
    "condition: service_healthy",
    "A11Y_APP_BASE_URL: http://portal:8090",
    "compose-runner.mjs",
):
    assert needle in compose, needle

script = Path("tools/check-a11y.sh").read_text()
assert "A11Y LAYER 1" in script
assert "A11Y LAYER 2" in script
assert "A11Y LAYER 3" in script
assert "A11Y LAYER 4" in script
assert "--exit-code-from a11y" in script
PY

echo "A11Y CONFIG CONTRACT: PASS"
