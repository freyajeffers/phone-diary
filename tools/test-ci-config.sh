#!/usr/bin/env bash
# Verify CI uses the repository-locked Supabase CLI rather than a floating install.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORKFLOW="$ROOT/.github/workflows/ci.yml"

python3 - "$WORKFLOW" <<'PY'
from pathlib import Path
import sys

workflow = Path(sys.argv[1]).read_text(encoding="utf-8").splitlines()


def block_for_job(name: str) -> list[str]:
    marker = f"  {name}:"
    try:
        start = next(i for i, line in enumerate(workflow) if line == marker)
    except StopIteration as exc:
        raise SystemExit(f"missing CI job: {name}") from exc
    end = len(workflow)
    for i in range(start + 1, len(workflow)):
        line = workflow[i]
        if line.startswith("  ") and not line.startswith("   "):
            end = i
            break
    return workflow[start:end]


def steps_for_job(lines: list[str]) -> list[list[str]]:
    steps: list[list[str]] = []
    current: list[str] | None = None
    for line in lines:
        if line.startswith("      - "):
            if current is not None:
                steps.append(current)
            current = [line]
        elif current is not None:
            current.append(line)
    if current is not None:
        steps.append(current)
    return steps


portal_steps = steps_for_job(block_for_job("portal"))


def step_named(name: str) -> list[str]:
    prefix = f"      - name: {name}"
    for step in portal_steps:
        if step[0] == prefix:
            return step
    raise SystemExit(f"missing CI step: {name}")


cache_step = next(
    step for step in portal_steps if step[0].startswith("      - uses: actions/setup-node@")
)
if "          cache: npm" not in cache_step:
    raise SystemExit("setup-node must enable npm caching")
cache_index = next(i for i, line in enumerate(cache_step) if "cache-dependency-path:" in line)
if cache_step[cache_index].strip() != "cache-dependency-path: |":
    raise SystemExit("CI cache dependency path must list both lockfiles")
cache_paths = {
    line.strip() for line in cache_step[cache_index + 1 :] if line.startswith("          ")
}
if not {"package-lock.json", "portal/package-lock.json"} <= cache_paths:
    raise SystemExit(f"CI cache must track both lockfiles, got: {sorted(cache_paths)}")

install_step = step_named("Install the locked Supabase CLI")
if any(line.strip().startswith("working-directory:") for line in install_step):
    raise SystemExit("locked Supabase CLI must install from the repository root")
if "        run: npm ci --ignore-scripts" not in install_step:
    raise SystemExit("locked Supabase CLI step must run npm ci --ignore-scripts")

start_step = step_named("Start the local stack")
if "        run: npx supabase start" not in start_step:
    raise SystemExit("local stack must use the locked npx Supabase binary")

pgtap_step = step_named("pgTAP")
if "        run: npx supabase test db" not in pgtap_step:
    raise SystemExit("pgTAP must use the locked npx Supabase binary")

# The red team is the only gate whose "could not run" looks like a pass, so the workflow
# has to run both halves: the suite's own tests (each attack proved able to fail) and the
# attacks themselves, which exit 3 rather than 0 when something could not be executed.
redteam_step = step_named("Red team (nine attacks, every one able to fail)")
redteam_runs = "\n".join(redteam_step)
for command in ("python3 tools/test_redteam.py", "python3 tools/redteam/redteam.py"):
    if command not in redteam_runs:
        raise SystemExit(f"red-team step must run {command}")
if "if: always()" not in "\n".join(step_named("Red-team report")):
    raise SystemExit("the red-team report must be kept even when the run fails")

run_values = [line.strip() for line in block_for_job("portal") if line.strip().startswith("run:")]
if any("supabase@latest" in value or "npm install --global supabase" in value for value in run_values):
    raise SystemExit("CI must not install a floating or global Supabase CLI")

# The internationalization gate. Phase 20's acceptance bullet names string completeness
# and the punitive-copy blocklist as CI steps, and the right-to-left frame is only proved
# by a browser; a step dropped from the workflow is a claim nobody checks any more. All
# three portal suites are named because the browser layer alone would pass while the
# catalogs drifted, and the catalogs alone would pass while a page overflowed 320px.
i18n_step = step_named("Internationalization (catalog, plurals, RTL frame)")
i18n_run = "\n".join(i18n_step)
for suite in ("test/i18n.test.mjs", "test/i18n-coverage.test.mjs", "test/i18n/browser.test.mjs"):
    if suite not in i18n_run:
        raise SystemExit(f"the portal i18n step must run {suite}")

# The Android half is a filtered task by name, for the same reason the Compose semantics
# contract is: an unqualified unit-test step would not prove the contract still exists.
android_runs = "\n".join(line for step in steps_for_job(block_for_job("android")) for line in step)
if "com.jeffers.phonediary.i18n.I18nContractTest" not in android_runs:
    raise SystemExit("the Android job must run the internationalization contract by name")

# The reproducibility job is the only place the "you can rebuild this APK" claim is
# proved. It has to run the gate with diffoscope required (an install step that
# silently did nothing would turn the gate into a hash comparison with a nicer name)
# and it has to keep the record.
reproducible = block_for_job("reproducible")
reproducible_runs = "\n".join(reproducible)
if "tools/reproducible_build.py --diffoscope require" not in reproducible_runs:
    raise SystemExit("reproducible job must run tools/reproducible_build.py with --diffoscope require")
if "pip install" not in reproducible_runs or "diffoscope" not in reproducible_runs:
    raise SystemExit("reproducible job must install diffoscope before requiring it")

# The release-plumbing job covers the tools that have no device and no secrets.
deploy_runs = "\n".join(block_for_job("deploy"))
for command in (
    "deploy/test_fdroid_watcher.py",
    "deploy/test_fdroid_mirror.py",
    "tools/test_reproducible_build.py",
):
    if command not in deploy_runs:
        raise SystemExit(f"deploy job must run {command}")

# The HIL bench's offline half: the catalogue gate and the fixture sweep. Both are cheap and
# neither needs a phone, so a workflow edit that drops them would leave the bench's rules
# unexercised until someone happened to run them by hand.
for command in ("tools/hil/oem_matrix.py --check", "tools/test_hil_bench.py"):
    if command not in deploy_runs:
        raise SystemExit(f"deploy job must run {command}")

print("CI config: PASS")
PY
