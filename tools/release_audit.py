#!/usr/bin/env python3
"""Source rules for the release pipeline. `tools/test_release_audit.py` holds the negative
controls, one per rule.

The dangerous properties of `tools/build-release.sh` are not in its output — they are in
*how* it runs: whether the keystore password is in the environment of processes that
outlive the build, whether it is on a command line `/proc` exposes, whether the artifact
reaches a watcher before it is verified, and whether the QR generator runs on a pinned
dependency set in a clean environment (R10-SC-01, R10-SC-02, R12-SC-06).

Those are all decidable by reading the script, which makes them a cheap gate — and a cheap
gate that cannot fail is decoration. Every rule here is paired with a mutation in the test
suite, and the suite asserts the rule notices.

The checks are line-based on purpose: a regular expression for a shell continuation is a
second place for an escaping mistake, and this file exists to make escaping mistakes
visible, not to have its own.
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "tools" / "build-release.sh"
QR_WORKFLOW = ROOT / ".github" / "workflows" / "signed-release.yml"
# The signer parse exists in three places, and all three read the same `apksigner` output:
# the release script (does this artifact carry the right key), the published-check (does the
# repository serve that artifact) and the watcher (may this artifact be indexed at all). A
# rule applied to one of them is a rule the other two can quietly contradict.
SIGNER_TARGETS = (
    SCRIPT,
    ROOT / "tools" / "verify-published.sh",
    ROOT / "deploy" / "fdroid-watcher.py",
)
CONTINUES = chr(92)


def code_only(text: str) -> str:
    """The script without its comments: prose about a bad pattern is not the pattern."""

    return "\n".join(
        line for line in text.splitlines() if not line.lstrip().startswith("#")
    )


def command_blocks(text: str) -> list[list[str]]:
    """Each shell command as its lines, joining backslash continuations."""

    lines = text.splitlines()
    blocks: list[list[str]] = []
    index = 0
    while index < len(lines):
        block = [lines[index]]
        while block[-1].rstrip().endswith(CONTINUES) and index + 1 < len(lines):
            index += 1
            block.append(lines[index])
        blocks.append(block)
        index += 1
    return blocks


class Rule:
    def __init__(self, name: str, description: str, check, break_it):
        self.name = name
        self.description = description
        self.check = check
        self.break_it = break_it

    def problems(self, text: str) -> list[str]:
        return [f"{self.name}: {message}" for message in self.check(code_only(text))]


def _no_ambient_export(text: str) -> list[str]:
    problems = []
    for line in text.splitlines():
        stripped = line.strip()
        if stripped == "set -a":
            problems.append("`set -a` exports every value the config defines")
        if stripped.startswith("source ") or stripped.startswith(". "):
            if "CFG" in stripped or "PD_RELEASE_ENV" in stripped:
                problems.append("the release config is sourced rather than parsed")
    return problems


def _break_ambient_export(text: str) -> str:
    return text.replace(
        "config_value() {", 'set -a\nsource "$CFG"\nset +a\n\nconfig_value() {', 1
    )


def _password_not_in_argv(text: str) -> list[str]:
    problems = []
    if "-storepass " in text:
        problems.append("`keytool -storepass <value>` puts the password in /proc/<pid>/cmdline")
    if "-storepass:env" not in text:
        problems.append("keytool must read the password through -storepass:env")
    return problems


def _break_password_argv(text: str) -> str:
    return text.replace("-storepass:env PD_KS_PASS", '-storepass "$KEYSTORE_PASSWORD"', 1)


def _password_scoped_to_gradle(text: str) -> list[str]:
    problems = []
    for line in text.splitlines():
        if line.lstrip().startswith("export ") and "PD_RELEASE_KEYSTORE_PASSWORD" in line:
            problems.append("the keystore password is exported to every later child")
    gradle = [block for block in command_blocks(text) if any("./gradlew" in l for l in block)]
    if not gradle:
        problems.append("no ./gradlew invocation found")
        return problems
    for block in gradle:
        first = block[0].strip()
        named = "\n".join(block)
        if not first.startswith("env"):
            problems.append("gradle must run under `env`, not with the shell's own environment")
        if 'PD_RELEASE_KEYSTORE_PASSWORD="$KEYSTORE_PASSWORD"' not in named:
            problems.append("gradle must receive the keystore password through `env`")
    return problems


def _break_password_scoping(text: str) -> str:
    return text.replace('  PD_RELEASE_KEYSTORE_PASSWORD="$KEYSTORE_PASSWORD" \\\n', "", 1)


def _qr_runs_isolated(text: str) -> list[str]:
    problems = []
    blocks = command_blocks(text)
    qr = [
        block
        for block in blocks
        if any("generate_device_owner_qr.py" in l or "requirements-qr.lock" in l for l in block)
    ]
    generator = [
        block for block in blocks if any("generate_device_owner_qr.py" in l for l in block)
    ]
    if not generator:
        problems.append("the QR generator is not invoked")
        return problems
    joined = "\n".join("\n".join(block) for block in qr)
    if not any(block[0].split()[0:2] == ["env", "-i"] for block in generator):
        problems.append("the QR generator must run under `env -i`")
    for token, message in (
        ("--require-hashes", "the QR dependency set must be hash-pinned"),
        ("tools/requirements-qr.lock", "the QR lockfile is not referenced"),
        ("--pinned-signer-sha256", "the QR generator must be told which signer to accept"),
        ("PINNED_SIGNER_SHA256=", "the pinned signer must reach the generator's environment"),
    ):
        if token not in joined:
            problems.append(message)
    return problems


def _break_qr_isolation(text: str) -> str:
    """Run the generator with the shell's own environment, and drop the hash pin."""

    lines = text.splitlines()
    for index, line in enumerate(lines):
        if line.strip().startswith("env -i "):
            lines[index] = line.replace("env -i ", "env ", 1)
            break
    return "\n".join(lines).replace("--require-hashes --no-deps", "--no-deps", 1)


def _publishes_only_from_staging(text: str) -> list[str]:
    problems = []
    for token, message in (
        ("FDROID_STAGING_DIR", "the artifact must be staged where the watcher reads"),
        (".provenance.json", "a staged artifact must carry its provenance"),
        ("signerSha256", "the provenance must name the signing certificate"),
    ):
        if token not in text:
            problems.append(message)
    return problems


def _break_staging(text: str) -> str:
    return text.replace(".provenance.json", "-meta.json")


def _every_rejection_moves_the_apk(text: str) -> list[str]:
    problems = []
    if "reject_apk()" not in text:
        problems.append("no reject_apk helper: a failed artifact stays where it was built")
        return problems
    if text.count('reject_apk "$APK"') < 6:
        problems.append("not every post-build refusal moves the APK out of the build directory")
    gate = text.find("verify-dpc-manifest.sh")
    if gate != -1 and "reject_apk" not in text[gate : gate + 400]:
        problems.append("the DPC manifest gate leaves a failed APK where a watcher could find it")
    return problems


def _break_rejection(text: str) -> str:
    return text.replace(
        '  reject_apk "$APK" "the compiled manifest failed the Device Owner gate"',
        '  echo "manifest gate failed"',
        1,
    )


def _reads_signer_by_scheme(text: str) -> list[str]:
    """The signer is read from a line whose label depends on the signature scheme.

    `apksigner verify --print-certs` prints `V2 Signer:` / `V3.0 Signer:` for a v2/v3-only
    APK and `Signer #1:` only for a v1 (multi-signer) archive. A parse anchored on
    `^Signer #` therefore reads this product's own releases as having no signer at all —
    which is not a wrong answer a build notices, it is every release refused.
    """
    problems = []
    if "certificate SHA-256 digest:" not in text:
        problems.append("no certificate-digest parse: the signer is never read")
    if "^Signer #" in text:
        problems.append(
            "the signer is matched as `^Signer #`, which apksigner prints only for a "
            "multi-signer v1 archive; a v2/v3 APK is labelled `V2 Signer:` / `V3.0 Signer:`"
        )
    if "Verified using v3 scheme" not in text:
        problems.append("the v3 scheme is not asserted")
    return problems


def _break_signer_label(text: str) -> str:
    return text.replace(
        "s/.*certificate SHA-256 digest: //p",
        "s/^Signer #1 certificate SHA-256 digest: //p",
        1,
    )


def _version_order_guard(text: str) -> list[str]:
    """The build refuses a code at or below the published maximum before staging it.

    The counter is a file, so the guard can only be a build-step check: it has to run
    with the package and code derived from the APK it just built, and it has to be
    before the artifact reaches the directory the watcher reads. A rule that only
    grepped for the script's name would pass if the call were moved after staging or
    given the wrong arguments, so all three are checked.
    """
    problems = []
    gate = text.find("check-version-order.sh")
    if gate == -1:
        problems.append("the build never calls the published-versionCode guard")
        return problems
    window = text[gate : gate + 800]
    for token in ('"$PACKAGE"', '"$VERSION_CODE"', '"$VERSION_NAME"'):
        if token not in window:
            problems.append(
                "the guard is not called with the package/version derived from the built APK"
            )
    staging = text.find("STAGING_DIR=${FDROID_STAGING_DIR")
    if staging == -1:
        problems.append("no staging hand-off found")
    elif gate > staging:
        problems.append("the artifact is staged before the published-versionCode guard runs")
    if "exit 1" not in text[gate : gate + 1200]:
        problems.append("a failed guard does not stop the build")
    return problems


def _break_version_order_guard(text: str) -> str:
    """Make the guard a no-op; the rule must notice the build no longer checks."""
    return text.replace('"$PROJECT_ROOT/tools/check-version-order.sh"', "'/bin/true'", 1)


def _hash_pinned_qr(text: str) -> list[str]:
    """The QR lockfile is pinned and the pipeline refuses a lock it does not recognise.

    `--require-hashes` already refuses a wheel whose bytes are not in the lockfile; what
    it cannot see is the lockfile itself being edited (a hash added for another wheel, a
    version moved). The pipeline therefore records the lockfile's own digest and compares
    it before installing, so tampering with the lock fails the build rather than widening
    what may be installed next to the keystore (R10-SC-01).
    """
    problems = []
    installs = [
        block
        for block in command_blocks(text)
        if "uv pip install" in "\n".join(block) and "requirements-qr.lock" in "\n".join(block)
    ]
    if not installs:
        problems.append("the QR lockfile is not installed by uv pip install")
        return problems
    whole = "\n".join(text.splitlines())
    for block in installs:
        joined = "\n".join(block)
        if "--require-hashes" not in joined:
            problems.append("the QR dependency set is installed without --require-hashes")
        guard = text.find("PD_QR_LOCK_SHA256=")
        if guard == -1:
            problems.append("the QR lockfile's own sha256 is not pinned before it is installed")
        elif guard > text.find(block[0]):
            problems.append("the lockfile digest is pinned after the install that reads it")
    if re.search(r"PD_QR_LOCK_SHA256=[0-9a-f]{64}", whole) is None:
        problems.append("PD_QR_LOCK_SHA256 is not a 64-hex digest")
    if "sha256sum" not in whole:
        problems.append("the lockfile digest is never computed with sha256sum")
    return problems


def _break_qr_lock(text: str) -> str:
    return text.replace("PD_QR_LOCK_SHA256=", "PD_QR_LOCK_UNPINNED=", 1)


RULES: list[Rule] = [
    Rule("no-global-export", "the config is parsed, never sourced",
         _no_ambient_export, _break_ambient_export),
    Rule("password-not-in-argv", "the password never reaches a command line",
         _password_not_in_argv, _break_password_argv),
    Rule("password-scoped", "the password is in gradle's environment and nothing else",
         _password_scoped_to_gradle, _break_password_scoping),
    Rule("staged", "publication happens through a verified staging directory",
         _publishes_only_from_staging, _break_staging),
    Rule("rejections-move", "a rejected artifact leaves the build directory",
         _every_rejection_moves_the_apk, _break_rejection),
    Rule("signer-by-scheme", "the signer is read from a scheme-labelled line",
         _reads_signer_by_scheme, _break_signer_label),
    Rule("version-order-guard", "the build refuses a non-increasing versionCode before staging",
         _version_order_guard, _break_version_order_guard),
]

QR_RULES: list[Rule] = [
    Rule("qr-isolated", "the QR generator runs pinned with no ambient secrets",
         _qr_runs_isolated, _break_qr_isolation),
    Rule("hash-pinned-qr", "the QR lockfile is hash-pinned and its own digest is pinned",
         _hash_pinned_qr, _break_qr_lock),
]


def audit(text: str, rules: list[Rule] = RULES) -> list[str]:
    problems: list[str] = []
    for rule in rules:
        problems.extend(rule.problems(text))
    return problems


def audit_qr_workflow(path: Path = QR_WORKFLOW) -> list[str]:
    """The QR isolation and lockfile-pin rules over signed-release.yml."""
    problems: list[str] = []
    for problem in audit(path.read_text(encoding="utf-8"), QR_RULES):
        problems.append(f"{path.relative_to(ROOT)}: {problem}")
    return problems


def audit_signer_files() -> list[str]:
    """The signer rule over every file that parses `apksigner --print-certs`."""
    rule = next(rule for rule in RULES if rule.name == "signer-by-scheme")
    problems: list[str] = []
    for path in SIGNER_TARGETS:
        for problem in rule.problems(path.read_text(encoding="utf-8")):
            problems.append(f"{path.relative_to(ROOT)}: {problem}")
    return problems


def main(argv: list[str]) -> int:
    path = Path(argv[1]) if len(argv) > 1 else SCRIPT
    problems = audit(path.read_text(encoding="utf-8"))
    if len(argv) <= 1:
        problems.extend(audit_qr_workflow())
        problems.extend(audit_signer_files())
    for problem in problems:
        print(f"FAIL {problem}", file=sys.stderr)
    if not problems:
        print(
            f"release script audit: PASS ({path.name} + {QR_WORKFLOW.name} + "
            f"{len(SIGNER_TARGETS)} signer parsers, {len(RULES) + len(QR_RULES)} rules)"
        )
    return 1 if problems else 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
