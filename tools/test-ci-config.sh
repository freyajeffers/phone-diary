#!/usr/bin/env bash
# Verify CI uses the repository-locked Supabase CLI rather than a floating install.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORKFLOW="$ROOT/.github/workflows/ci.yml"

python3 - "$WORKFLOW" <<'PY'
from pathlib import Path
import sys

WORKFLOW_PATH = Path(sys.argv[1])
ROOT = WORKFLOW_PATH.resolve().parents[2]
workflow = WORKFLOW_PATH.read_text(encoding="utf-8").splitlines()
codeql = WORKFLOW_PATH.with_name("codeql.yml").read_text(encoding="utf-8").splitlines()


def block_for_job(name: str, lines: list[str] | None = None) -> list[str]:
    lines = workflow if lines is None else lines
    marker = f"  {name}:"
    try:
        start = next(i for i, line in enumerate(lines) if line == marker)
    except StopIteration as exc:
        raise SystemExit(f"missing CI job: {name}") from exc
    end = len(lines)
    for i in range(start + 1, len(lines)):
        line = lines[i]
        if line.startswith("  ") and not line.startswith("   "):
            end = i
            break
    return lines[start:end]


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
if "npm ci --ignore-scripts" not in "\n".join(install_step):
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
verify_step = step_named("Offline chain verification (family chain, six links)")
if "node --test tools/verify-family-chain.test.mjs" not in "\n".join(verify_step):
    raise SystemExit("CI must run the offline chain verifier's tests")

standalone_step = step_named("Standalone verifier (structural and SAS parity)")
standalone_runs = "\n".join(standalone_step)
for command in (
    "node tools/verify-standalone/seal.mjs --check",
    "node --test tools/verify-standalone/verify-standalone.test.mjs",
):
    if command not in standalone_runs:
        raise SystemExit(f"standalone verifier step must run {command}")

browser_verify_step = step_named("Standalone verifier in Chromium")
if "npx playwright test --config playwright.verify.config.mjs" not in "\n".join(browser_verify_step):
    raise SystemExit("CI must drive the standalone verifier in Chromium")

redteam_step = step_named("Red team (thirteen attacks, every one able to fail)")
redteam_runs = "\n".join(redteam_step)
for command in ("python3 tools/test_redteam.py", "python3 tools/redteam/redteam.py"):
    if command not in redteam_runs:
        raise SystemExit(f"red-team step must run {command}")
if "if: always()" not in "\n".join(step_named("Red-team report")):
    raise SystemExit("the red-team report must be kept even when the run fails")

run_values = [line.strip() for line in block_for_job("portal") if line.strip().startswith("run:")]
if any("supabase@latest" in value or "npm install --global supabase" in value for value in run_values):
    raise SystemExit("CI must not install a floating or global Supabase CLI")

# The licence audit has to run on every push: a dependency change that breaks the GPL
# promise is otherwise invisible until someone reads the lockfile. Both commands are
# asserted, because the self-tests are what make the audit's PASS mean anything.
licence_step = step_named("Licence audit (GPL-3.0, attribution, no proprietary SDKs)")
licence_run = "\n".join(licence_step)
for command in ("node tools/licensing/test_license_audit.mjs", "node tools/licensing/license-audit.mjs"):
    if command not in licence_run:
        raise SystemExit(f"licence audit step must run {command}")

# The governance documents are asserted for the same reason: a security policy or a
# storefront nobody validates on a pull request is a file that rots quietly. Both commands
# are named, because the self-test is what makes the check's PASS mean anything.
governance_step = step_named("Governance documents (security policy, contribution terms, storefront)")
governance_run = "\n".join(governance_step)
for command in ("node tools/governance/check-docs.mjs --self-test", "node tools/governance/check-docs.mjs"):
    if command not in governance_run:
        raise SystemExit(f"governance step must run {command}")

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
if "pip install" in reproducible_runs or "diffoscope" not in reproducible_runs:
    raise SystemExit("reproducible job must install diffoscope before requiring it")

# The release-plumbing job covers the tools that have no device and no secrets.
deploy_runs = "\n".join(block_for_job("deploy"))
for command in (
    "deploy/test_fdroid_watcher.py",
    "deploy/test_fdroid_mirror.py",
    "tools/test_reproducible_build.py",
    "tools/test_install_diffoscope.py",
):
    if command not in deploy_runs:
        raise SystemExit(f"deploy job must run {command}")

# The HIL bench's offline half: the catalogue gate and the fixture sweep. Both are cheap and
# neither needs a phone, so a workflow edit that drops them would leave the bench's rules
# unexercised until someone happened to run them by hand.
for command in ("tools/hil/oem_matrix.py --check", "tools/test_hil_bench.py"):
    if command not in deploy_runs:
        raise SystemExit(f"deploy job must run {command}")


# --- supply chain: the workflow's own toolchain is pinned ------------------------------
#
# Every job that runs `./gradlew` executes code that arrives with the pull request. The
# wrapper jar is the first thing that runs, before any gate in this repository, so
# `validate-wrappers` is the one setting that makes a swapped wrapper a red build rather
# than a compromised one (R10-SC-03, R12-SC-03). `cache-read-only` outside master is the
# matching rule for the shared Gradle cache: a pull request that writes to it can seed
# every later run (R12-SC-03).
WANTED_GRADLE_OPTIONS = (
    "          validate-wrappers: true",
    "          cache-read-only: ${{ github.ref != 'refs/heads/master' }}",
)


def gradle_steps(lines: list[str], job: str) -> list[list[str]]:
    return [
        step
        for step in steps_for_job(block_for_job(job, lines))
        if any("uses: gradle/actions/setup-gradle@" in line for line in step)
    ]


gradle_jobs = {
    ("ci.yml", "android"): gradle_steps(workflow, "android"),
    ("ci.yml", "reproducible"): gradle_steps(workflow, "reproducible"),
    ("codeql.yml", "analyze"): gradle_steps(codeql, "analyze"),
}
for (name, job), steps in gradle_jobs.items():
    if len(steps) != 1:
        raise SystemExit(f"{name}:{job} must have exactly one setup-gradle step, has {len(steps)}")
    for option in WANTED_GRADLE_OPTIONS:
        if option not in steps[0]:
            raise SystemExit(f"{name}:{job} setup-gradle is missing {option.strip()}")

# validate-wrappers compares the wrapper against Gradle's published checksums *for the
# version gradle-wrapper.properties declares*, so a jar and a properties file swapped
# together to an older, internally consistent release would validate. The repository's
# own pin names the one jar it ships, and it has to run before setup-gradle in every job
# that runs ./gradlew: a pin after the step that uses the wrapper checks nothing.
WRAPPER_PIN = "      - name: Gradle wrapper pin"
for job in ("android", "reproducible"):
    steps = steps_for_job(block_for_job(job))
    pin_steps = [step for step in steps if step[0] == WRAPPER_PIN]
    if len(pin_steps) != 1:
        raise SystemExit(f"ci.yml:{job} must have exactly one Gradle wrapper pin step, has {len(pin_steps)}")
    if "require_pinned_wrapper" not in "\n".join(pin_steps[0]):
        raise SystemExit(f"ci.yml:{job} wrapper pin step must call require_pinned_wrapper")
    gradle_index = next(
        i for i, step in enumerate(steps) if step[0].startswith("      - uses: gradle/actions/setup-gradle@")
    )
    if steps.index(pin_steps[0]) > gradle_index:
        raise SystemExit(f"ci.yml:{job}: the Gradle wrapper pin must run before setup-gradle")

portal_dependencies = step_named("Portal dependencies")
portal_dependencies_text = "\n".join(portal_dependencies)
if "npm ci --ignore-scripts" not in portal_dependencies_text:
    raise SystemExit("the portal dependency install must pass --ignore-scripts")
if "PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD" not in portal_dependencies_text:
    raise SystemExit("the portal dependency install must refuse Playwright's postinstall download")

browser_step = "\n".join(step_named("Install the pinned browser"))
for token in ("--with-deps", "chromium", "--no-install"):
    if token not in browser_step:
        raise SystemExit(f"the pinned browser step must pass {token}")
if "--no-shell" in browser_step:
    raise SystemExit("the pinned browser step must install the default headless shell")
if "playwright@" in browser_step:
    raise SystemExit("the pinned browser step must not name a playwright version: it comes from the lockfile")

# The browser build is chosen by the Playwright version, so the version is what is pinned.
package_json = (ROOT / "portal" / "package.json").read_text(encoding="utf-8")
for dependency in ("@playwright/test",):
    marker = f'"{dependency}": "'
    start = package_json.find(marker)
    if start == -1:
        raise SystemExit(f"portal/package.json does not declare {dependency}")
    declared = package_json[start + len(marker) : package_json.index('"', start + len(marker))]
    if declared[0] in "^~><*" or declared.endswith("x"):
        raise SystemExit(f"{dependency} must be an exact version, got {declared!r}")

# ...and the lockfile is what npm ci actually installs, so the pin is only real if the
# lockfile agrees with it. That is check-portal-deps.py's job; it runs here so a workflow
# edit cannot drop it, and by the pin step in the portal job so it runs before the browser.
portal_pin_step = "\n".join(step_named("Portal dependency pins"))
for command in ("tools/check-portal-deps.py", "tools/test_check_portal_deps.py"):
    if command not in portal_pin_step:
        raise SystemExit(f"the portal dependency-pin step must run {command}")

# No floating Playwright anywhere in the portal job: `npx playwright@latest` (or any
# explicitly versioned install) would bypass the lockfile-resolved browser.
portal_runs = "\n".join(line for step in portal_steps for line in step)
for floating in ("playwright@latest", "playwright@next", "@playwright/test@"):
    if floating in portal_runs:
        raise SystemExit(f"the portal job must not install {floating}: the version comes from the lockfile")

# Stage 1B visual checks are merge gates, not optional diagnostics. The Portal uploader must
# survive a failed Playwright step, and the Android step must validate Roborazzi's comparison
# total rather than the small number of JUnit methods that drive the matrix.
visual_step = step_named("Visual regression matrix")
visual_step_text = "\n".join(visual_step)
if "npm run test:visual" not in visual_step_text:
    raise SystemExit("the Portal visual regression step must run the Playwright matrix")
if "-ne 126" not in visual_step_text or "120 page + 6 modal" not in visual_step_text:
    raise SystemExit("the Portal visual regression step must enforce 126 screenshots")
portal_visual_artifacts = step_named("Upload Portal visual matrix artifacts")
portal_visual_artifacts_text = "\n".join(portal_visual_artifacts)
if "if: always()" not in portal_visual_artifacts_text:
    raise SystemExit("Portal visual artifacts must upload with if: always()")
for path in (
    "portal/test/visual/__screenshots__/**",
    "portal/test-results/**",
    "portal/playwright-report/**",
):
    if path not in portal_visual_artifacts_text:
        raise SystemExit(f"Portal visual artifacts must include {path}")

android_steps = steps_for_job(block_for_job("android"))
android_visual = next(
    (step for step in android_steps if step[0] == "      - name: Visual matrix (5 themes x 3 widths x 2 font scales)"),
    None,
)
if android_visual is None:
    raise SystemExit("missing Android visual matrix step")
android_visual_text = "\n".join(android_visual)
for token in (
    ":app:verifyRoborazziDebug --tests",
    "results-summary.json",
    "-ne 270",
):
    if token not in android_visual_text:
        raise SystemExit(f"Android visual matrix must enforce {token}")
android_visual_artifacts = next(
    (step for step in android_steps if step[0] == "      - name: Upload Android visual matrix artifacts"),
    None,
)
if android_visual_artifacts is None or "if: always()" not in "\n".join(android_visual_artifacts):
    raise SystemExit("Android visual artifacts must upload with if: always()")

visual_gate = block_for_job("visual-regression-gate")
visual_gate_text = "\n".join(visual_gate)
if "name: Visual regression gate (required)" not in visual_gate_text:
    raise SystemExit("missing required visual regression gate check name")
if "if: always()" not in visual_gate_text or "needs: [portal, android]" not in visual_gate_text:
    raise SystemExit("visual regression gate must always evaluate both visual jobs")
for result in ("needs.portal.result", "needs.android.result"):
    if result not in visual_gate_text:
        raise SystemExit(f"visual regression gate must fail closed on {result}")

# diffoscope explains a reproducibility failure; the gate compares the hashes itself. It
# is installed from the pinned packages rather than from the runner's apt index, because
# the index is what changed the tool between runs (ubuntu-24.04 served 249, then 259):
# the installer verifies each archive against DIFFOSCOPE_PACKAGES in
# tools/reproducible_build.py, and the gate refuses any other version under
# `--diffoscope require` (R12-SC-01). A pin nobody invokes is a comment, so both ends are
# asserted here.
reproducible_commands = "\n".join(
    line for line in reproducible if line.strip().startswith(("run:", "- run:"))
)
if "pip install" in reproducible_commands:
    raise SystemExit("the reproducible job must not pip-install anything; diffoscope is pinned")
diffoscope_step = "\n".join(
    "\n".join(step)
    for step in steps_for_job(reproducible)
    if "diffoscope" in "\n".join(step) and "install_diffoscope" in "\n".join(step)
)
if "python3 tools/install_diffoscope.py" not in diffoscope_step:
    raise SystemExit(
        "the reproducible job must install diffoscope from the pinned packages "
        "(tools/install_diffoscope.py), not from the runner's apt index"
    )
if "sudo apt-get install" in reproducible_runs:
    raise SystemExit(
        "the reproducible job must not apt-get install: the version is then whatever "
        "the image's index serves that day"
    )

# The release-pipeline gates have to run where a workflow edit cannot drop them.
for command in (
    "tools/test-ci-config.sh",
    "tools/test-release-guard.sh",
    "tools/test-release-config.sh",
    "tools/release_audit.py",
    "tools/test_verify_published.sh",
    # The three suites that hold S0-5's ops and systemd hardening: the restore drill's
    # artifact handling (R12-SC-04), the embedding worker's sandbox and credential
    # (R12-SC-05), and the stack firewall's DOCKER-USER/IPv6 rules (R12-SC-07). A step
    # removed from the workflow is a claim nobody checks any more.
    "tools/backup/test_verify_restore.py",
    "deploy/test_embed_worker.py",
    "deploy/test_stack_firewall.py",
    "node --test tools/ops/test_worker_token.mjs",
    "node --test tools/witness/anchor-chains.test.mjs",
    "python3 tools/witness/drill_worm_checkpoints.py",
    "bash tools/ops/test_status.sh",
    # The v1.0.0 launch gate's definition check and its own negative controls: a dropped
    # checklist row or a ledger that no longer parses must fail a pull request, not only
    # the launch day.
    "python3 tools/launch/test_launch_gate.py",
    "python3 tools/launch/checklist.py verify-definition",
    "python3 tools/launch/evidence.py --check",
    # The witness-bundle verifier and its fixtures: the bundle is what a parent hands a
    # third party, so a dropped step would retire the only check that it still verifies.
    "python3 tools/verify/test_witness_bundle.py",
    "python3 tools/verify/gen-witness-fixtures.py --check",
):
    if command not in deploy_runs:
        raise SystemExit(f"deploy job must run {command}")

# The witness integration run lives in its own workflow so headless Chromium startup
# flakes stay isolated from Release plumbing while still checking the monitor -> bundle
# -> both verifiers seam on every PR and push to master.
witness_path = WORKFLOW_PATH.with_name("witness-integration.yml")
if not witness_path.exists():
    raise SystemExit("missing .github/workflows/witness-integration.yml")
witness_text = witness_path.read_text(encoding="utf-8")
if "python3 tools/verify/integration_run.py" not in witness_text:
    raise SystemExit("witness-integration.yml must run python3 tools/verify/integration_run.py")
if "contents: read" not in witness_text:
    raise SystemExit("witness-integration.yml must keep permissions scoped to contents: read")
for line in witness_text.splitlines():
    stripped = line.strip()
    if not stripped.startswith(("- uses:", "uses:")):
        continue
    reference = stripped.split("uses:", 1)[1].strip().split(" #", 1)[0]
    if "@" not in reference or len(reference.rsplit("@", 1)[1]) != 40:
        raise SystemExit(f"witness-integration.yml action must be pinned to a 40-char commit SHA: {reference}")

# The release workflow (R4-04). It is the one place a compromised token could
# publish, and it now also holds the release keystore, so its shape is asserted
# rather than eyeballed: every action pinned to a commit, a human approval
# through an environment, the keystore confined to the signing job, and a
# separate signing-free job that produces the attestation from OIDC.
signed_path = WORKFLOW_PATH.with_name("signed-release.yml")
if not signed_path.exists():
    raise SystemExit("missing .github/workflows/signed-release.yml")
if WORKFLOW_PATH.with_name("release.yml").exists():
    raise SystemExit("release.yml is superseded by signed-release.yml; remove it rather than run two release paths")
signed = signed_path.read_text(encoding="utf-8").splitlines()
signed_text = "\n".join(signed)

if 'tags: ["v*"]' not in signed_text:
    raise SystemExit("signed-release.yml must trigger on a v* tag")
if "workflow_dispatch:" not in signed_text:
    raise SystemExit("signed-release.yml must also be dispatchable by hand")
if "environment: release" not in signed_text:
    raise SystemExit("release must run behind the `release` environment, so a person approves it")
if "contents: write" not in signed_text:
    raise SystemExit("signed-release.yml needs contents: write to attach the verified APK")

import re

import ast

for line in signed:
    stripped = line.strip()
    if not stripped.startswith(("- uses:", "uses:")):
        continue
    reference = stripped.split("uses:", 1)[1].strip().split(" #", 1)[0]
    _, _, pinned = reference.partition("@")
    if not re.fullmatch(r"[0-9a-f]{40}", pinned):
        raise SystemExit(f"signed-release.yml action is not pinned to a 40-character commit: {reference}")

for needed in (
    "tools/fdroid_next_version_code.py",
    "tools/test_fdroid_next_version_code.py",
    "PD_PINNED_SIGNING_KEYS",
    "PD_PORTAL_URL",
):
    if needed not in signed_text:
        raise SystemExit(f"signed-release.yml must use {needed}")
# The DPC manifest gate is inside tools/build-release.sh now, which the release job runs;
# naming it here as well would be a second copy of the same check.
if "verify-dpc-manifest.sh" not in (ROOT / "tools" / "build-release.sh").read_text(encoding="utf-8"):
    raise SystemExit("tools/build-release.sh must run the DPC manifest gate")
# The pinned policy key reaches gradle as -PpdPinnedSigningKeys, written by build-release.sh
# from the release configuration; -PpdVersionCode is the only property the workflow passes.
if "-PpdVersionCode=" not in signed_text:
    raise SystemExit("signed-release.yml must pass the resolved versionCode to the build")
if "-PpdPinnedSigningKeys=" not in (ROOT / "tools" / "build-release.sh").read_text(encoding="utf-8"):
    raise SystemExit("tools/build-release.sh must embed the pinned policy signing key")

signing_job = block_for_job("release", signed)
evidence_job = block_for_job("evidence", signed)
signing_text = "\n".join(signing_job)
evidence_text = "\n".join(evidence_job)

if "secrets.PD_RELEASE_KEYSTORE_BASE64" not in signing_text:
    raise SystemExit("the release job must materialise the keystore from the environment secret")
for forbidden in ("secrets.", "KEYSTORE_PASSWORD", "key.properties"):
    if forbidden in evidence_text:
        raise SystemExit(f"the evidence job must not read a signing secret ({forbidden}): it proves the tree, not the key")
for needed in ("contents: read", "id-token: write", "attestations: write"):
    if needed not in evidence_text:
        raise SystemExit(f"the evidence job needs `{needed}` (least privilege for provenance)")
if "tools/reproducible_build.py" not in evidence_text:
    raise SystemExit("the evidence job must build the tree twice")
if "actions/attest-build-provenance@" not in evidence_text:
    raise SystemExit("the evidence job must attest the unsigned digest")

# The keystore must be removed before the artifact is uploaded, not merely at job end.
remove_at = signing_text.find("Remove the keystore")
upload_at = signing_text.find("actions/upload-artifact@")
if remove_at == -1 or upload_at == -1 or remove_at > upload_at:
    raise SystemExit("signed-release.yml must delete the keystore before uploading the artifact")

# --- keystore isolation (R10-SC-01) -----------------------------------------------------
#
# The password must not be a job-level or workflow-level variable: an `env:` block there
# puts it in the environment of every step, third-party actions included. It is written
# into one owner-only file, and tools/build-release.sh gives it to the single gradle
# invocation that needs it. The workflow used to name PD_RELEASE_KEYSTORE and the alias at
# job level as well; the script reads both from the file.
job_env_lines = []
inside_env = False
for line in signing_job:
    if line == "    env:":
        inside_env = True
        continue
    if inside_env:
        if line.startswith("      "):
            job_env_lines.append(line.strip())
        elif line.strip():
            inside_env = False
for forbidden in ("PD_RELEASE_KEYSTORE_PASSWORD", "PD_RELEASE_KEYSTORE:", "PD_RELEASE_KEY_ALIAS", "GITHUB_TOKEN:", "GH_TOKEN:"):
    if any(entry.startswith(forbidden) for entry in job_env_lines):
        raise SystemExit(f"the release job must not put {forbidden.rstrip(':')} in its job-level env")
if "secrets.PD_RELEASE_KEYSTORE_PASSWORD" not in signing_text:
    raise SystemExit("the release job must read the keystore password from the environment secret")
if "PD_RELEASE_KEYSTORE_PASSWORD=" not in signing_text or "release.env" not in signing_text:
    raise SystemExit("the keystore password must be written to the release configuration file")
if "./tools/build-release.sh" not in signing_text:
    raise SystemExit("the release job must build through tools/build-release.sh, the script that verifies before staging")
if "tools/check-signing-allowlist.py" not in signing_text:
    raise SystemExit("the release job must check the staged APK against the signing allowlist")
if signing_text.find("./tools/build-release.sh") > signing_text.find("tools/check-signing-allowlist.py"):
    raise SystemExit("the allowlist check must run after the build that stages the APK")

# --- workflow permissions, token scoping, and checkout credentials ---------------------
#
# Every workflow defaults to read-only contents at the top level so newly added jobs
# cannot accidentally inherit write permissions. In signed-release.yml, contents: write
# is scoped to the release job, and GITHUB_TOKEN / GH_TOKEN are passed only to the two
# steps that call the GitHub API. Every actions/checkout step disables persisted Git
# credentials so later steps cannot reuse a token left in .git/config.
def top_level_permissions(lines: list[str]) -> list[str]:
    try:
        start = next(i for i, line in enumerate(lines) if line == "permissions:")
    except StopIteration:
        return []
    entries: list[str] = []
    for line in lines[start + 1 :]:
        if not line.strip():
            continue
        if line.startswith("  "):
            stripped = line.strip()
            if not stripped.startswith("#"):
                entries.append(stripped)
        else:
            break
    return entries


def job_permissions(job_lines: list[str]) -> list[str]:
    entries: list[str] = []
    inside = False
    for line in job_lines:
        if line == "    permissions:":
            inside = True
            continue
        if inside:
            if line.startswith("      "):
                stripped = line.strip()
                if stripped and not stripped.startswith("#"):
                    entries.append(stripped)
            elif line.strip():
                break
    return entries


def step_block_entries(step_lines: list[str], key: str) -> dict[str, str]:
    entries: dict[str, str] = {}
    inside = False
    marker = f"        {key}:"
    for line in step_lines:
        if line == marker:
            inside = True
            continue
        if inside:
            if line.startswith("          "):
                stripped = line.strip()
                if stripped and not stripped.startswith("#") and ":" in stripped:
                    k, v = stripped.split(":", 1)
                    entries[k.strip()] = v.strip()
            elif line.strip():
                break
    return entries


def jobs_in_workflow(lines: list[str]) -> list[str]:
    try:
        start = next(i for i, line in enumerate(lines) if line == "jobs:")
    except StopIteration:
        return []
    jobs: list[str] = []
    for line in lines[start + 1 :]:
        if line and not line[0].isspace() and not line.startswith("#"):
            break
        if line.startswith("  ") and not line.startswith("   "):
            stripped = line.strip()
            if stripped.endswith(":") and not stripped.startswith("#"):
                jobs.append(stripped[:-1])
    return jobs


all_workflows = (
    ("ci.yml", workflow),
    ("codeql.yml", codeql),
    ("signed-release.yml", signed),
    ("witness-integration.yml", witness_text.splitlines()),
)

for wf_name, wf_lines in all_workflows:
    perms = top_level_permissions(wf_lines)
    if perms != ["contents: read"]:
        raise SystemExit(
            f"{wf_name} must declare top-level `permissions: contents: read` only, got: {perms!r}"
        )

if job_permissions(signing_job) != ["contents: write"]:
    raise SystemExit(
        f"signed-release.yml:release must declare job-level `permissions: contents: write`, "
        f"got: {job_permissions(signing_job)!r}"
    )

total_checkouts = 0
for wf_name, wf_lines in all_workflows:
    wf_checkouts = 0
    for job_name in jobs_in_workflow(wf_lines):
        for step in steps_for_job(block_for_job(job_name, wf_lines)):
            if not any("uses: actions/checkout@" in line for line in step):
                continue
            wf_checkouts += 1
            total_checkouts += 1
            with_entries = step_block_entries(step, "with")
            if with_entries.get("persist-credentials") != "false":
                raise SystemExit(
                    f"{wf_name}:{job_name} actions/checkout step must set `persist-credentials: false`"
                )
    if wf_checkouts == 0:
        raise SystemExit(f"{wf_name} had no actions/checkout steps to verify")

# The versionCode allocator must skip codes that are already taken. The published
# F-Droid index lags a GitHub release (the watcher polls), so the reader can hand out
# a code whose APK already exists: v0.36.0 shipped 2026122201, the same code as
# v0.35.1, because the index still showed 2026121621. The release asset list is the
# source that is never behind, and it is parsed with a regex that matches the names
# the workflow actually uploads (a doubly escaped regex matches nothing and the guard
# silently degrades to the index alone).
signing_steps = steps_for_job(signing_job)
allocator_step = next(
    (step for step in signing_steps
     if any("Next versionCode from the published F-Droid index" in line for line in step)),
    None,
)
if allocator_step is None:
    raise SystemExit("signed-release.yml must have the next-versionCode step")
publish_step = next(
    (step for step in signing_steps
     if any("Publish the verified APK to a GitHub release" in line for line in step)),
    None,
)
if publish_step is None:
    raise SystemExit("signed-release.yml must have the publish step")
if step_block_entries(allocator_step, "env").get("GITHUB_TOKEN") != "${{ github.token }}":
    raise SystemExit("the next-versionCode step must receive GITHUB_TOKEN in its step env")
if step_block_entries(publish_step, "env").get("GH_TOKEN") != "${{ github.token }}":
    raise SystemExit("the publish step must receive GH_TOKEN in its step env")
for step in signing_steps:
    step_env = step_block_entries(step, "env")
    if "GITHUB_TOKEN" in step_env and step is not allocator_step:
        raise SystemExit(f"unexpected GITHUB_TOKEN in release step: {step[0].strip()}")
    if "GH_TOKEN" in step_env and step is not publish_step:
        raise SystemExit(f"unexpected GH_TOKEN in release step: {step[0].strip()}")
allocator_text = "\n".join(allocator_step)
if "github-releases.json" not in allocator_text:
    raise SystemExit("the versionCode allocator must read the GitHub release assets as a monotonic source")
match = re.search(r'pattern = re\.compile\((r"[^"]*")\)', allocator_text)
if match is None:
    raise SystemExit("the versionCode allocator must match APK asset names")
try:
    asset_pattern = ast.literal_eval(match.group(1))
except (SyntaxError, ValueError) as exc:
    raise SystemExit(f"the versionCode asset pattern is not a literal: {exc}") from exc
if not re.fullmatch(asset_pattern, "com.jeffers.phonediary_2026122201.apk"):
    raise SystemExit(
        f"the versionCode asset pattern {asset_pattern!r} does not match "
        "com.jeffers.phonediary_2026122201.apk, so GitHub releases would never be seen"
    )
# The allocator starts from the reader's code (today's date, day counter) and clamps
# up inside the loop, so the published maximum only has to keep it monotonic. The
# guard checks that clamp: a candidate at or below the published maximum is raised
# to exactly one above it, or a release could reuse a code.
if not re.search(
    r'if \[ "\$CANDIDATE" -le "\$PD_PUBLISHED_VERSION_CODE" \]; then\s*\n\s*CANDIDATE=\$\(\(PD_PUBLISHED_VERSION_CODE \+ 1\)\)',
    allocator_text,
):
    raise SystemExit("the versionCode allocator must keep its candidate above the published maximum")
# The candidate loop must test the code against the asset listing the Python
# half writes, not grep the raw response: the API returns compact JSON
# ('"name":"x"'), so a probe written for '"name": "x"' matched nothing and the
# skip silently never fired even after the regex was fixed.
if 'grep -Fxq "${CANDIDATE}" "$RUNNER_TEMP/github-asset-codes.txt"' not in allocator_text:
    raise SystemExit("the versionCode allocator must skip codes listed as GitHub release assets")
if "github-asset-codes.txt" not in allocator_text.split("grep -Fxq", 1)[0]:
    raise SystemExit("the versionCode allocator must write the asset listing it tests against")

print("CI config: PASS")
PY
