#!/usr/bin/env python3
"""The signing allowlist, and every reader held to it (R10-SC-02).

`tools/signing-allowlist.json` is the one statement of which certificate this project
accepts for which package. It is only worth having if the copies that cannot read it at
run time say the same thing, so this checker fails when any of them disagrees:

  * the Android updater (`SigningAllowlist.kt`), which is compiled into the phone;
  * the portal's release-gate page (`portal/src/lib/updates.js`), which is a copy by
    necessity and already has a test comparing the two strings;
  * the QR generator (`generate_device_owner_qr.py`), the release script and the
    published-APK check, which are given the digest as an argument by the pipeline;
  * the F-Droid watcher's pin file, which lives outside this repository and is
    therefore only checked when `--pins FILE` names it.

And, for the pin to mean anything, the file itself has to be well formed: one 64-hex
digest per package, the app's own package present.

`tools/test_check_signing_allowlist.py` breaks each of those in turn to prove this check
can fail.

    tools/check-signing-allowlist.py
    tools/check-signing-allowlist.py --staged <dir>   # the APK(s) there, off the bytes
    tools/check-signing-allowlist.py --pins ~/.config/systemd/user/fdroid-watcher.service.d/pins.conf
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ALLOWLIST = ROOT / "tools" / "signing-allowlist.json"
OWN_PACKAGE = "com.jeffers.phonediary"
SHA256 = re.compile(r"^[0-9a-f]{64}$")
# `apksigner verify --print-certs` labels the signer by scheme; `Signer #N` is the v1
# archive shape. The public-key digest on the next line is a different value.
SIGNER_LINE = re.compile(
    r"^(?:Signer #\d+|V\d+(?:\.\d+)? Signer(?: #\d+)?):? certificate SHA-256 digest:\s*([0-9a-fA-F:]+)",
    re.MULTILINE,
)


def load(path: Path = ALLOWLIST) -> tuple[dict[str, str], list[str]]:
    """The allowlist's package->digest map, and everything wrong with the file."""
    problems: list[str] = []
    try:
        document = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        return {}, [f"cannot read {path}: {error}"]
    if document.get("schema") != "pd-signing-allowlist-v1":
        problems.append(f"schema is {document.get('schema')!r}, expected 'pd-signing-allowlist-v1'")
    packages = document.get("packages")
    if not isinstance(packages, dict) or not packages:
        return {}, problems + ["the file declares no packages"]
    for package, digest in packages.items():
        if not isinstance(digest, str) or not SHA256.fullmatch(digest):
            problems.append(f"{package}: {digest!r} is not a lowercase 64-hex SHA-256 digest")
    if OWN_PACKAGE not in packages:
        problems.append(f"the app's own package {OWN_PACKAGE} is not in the allowlist")
    return {k: v for k, v in packages.items() if isinstance(v, str)}, problems


def kotlin_map_problems(text: str, allowed: dict[str, str]) -> list[str]:
    """The compiled map in SigningAllowlist.kt against the file."""
    own_package = re.search(r'const\s+val\s+OWN_PACKAGE\s*=\s*"([a-z][a-z0-9_.]*)"', text)
    expanded = text
    if own_package is not None:
        expanded = re.sub(r"\bOWN_PACKAGE\b", f'"{own_package.group(1)}"', text)
    entries = dict(
        re.findall(r'"([a-z][a-z0-9_.]*)"\s+to\s+"?([0-9a-f]{64})"?', expanded)
    )
    problems = []
    if not entries:
        problems.append("SigningAllowlist.kt declares no package->digest entries")
    for package, digest in entries.items():
        if allowed.get(package) != digest:
            problems.append(
                f"SigningAllowlist.kt pins {package} to {digest[:16]}…, the allowlist says "
                f"{(allowed.get(package) or '<absent>')[:16]}…"
            )
    for package in allowed:
        if package not in entries:
            problems.append(f"SigningAllowlist.kt does not pin {package}, which the allowlist does")
    return problems


def portal_pin_problems(text: str, allowed: dict[str, str]) -> list[str]:
    match = re.search(
        r'TRUSTED_SELF_SIGNER_SHA256\s*=\s*"([0-9a-f]{64})"', text
    )
    if match is None:
        return ["portal/src/lib/updates.js declares no TRUSTED_SELF_SIGNER_SHA256"]
    if match.group(1) != allowed.get(OWN_PACKAGE):
        return [
            f"the portal trusts {match.group(1)[:16]}…, the allowlist says "
            f"{(allowed.get(OWN_PACKAGE) or '<absent>')[:16]}…"
        ]
    return []


def pin_file_problems(text: str, allowed: dict[str, str]) -> list[str]:
    """`package=digest` pairs in an environment file (the watcher's pins.conf)."""
    problems = []
    seen = 0
    for package, digest in re.findall(r"([a-z][a-z0-9_.]*)=([0-9a-fA-F:]{64,95})", text):
        normalized = digest.replace(":", "").lower()
        seen += 1
        if allowed.get(package) != normalized:
            problems.append(
                f"{package} is pinned to {normalized[:16]}… in the pin file, the allowlist "
                f"says {(allowed.get(package) or '<absent>')[:16]}…"
            )
    if not seen:
        problems.append("the pin file names no package=digest pair")
    return problems


def apk_signer(apk: Path, apksigner: str | None = None) -> tuple[str | None, int, list[str]]:
    """(sole signer digest or None, number of signers, problems) from the APK's bytes."""
    executable = apksigner or os.environ.get("PD_APKSIGNER") or "apksigner"
    try:
        result = subprocess.run(
            [executable, "verify", "--print-certs", "--verbose", str(apk)],
            capture_output=True,
            text=True,
            check=False,
        )
    except FileNotFoundError:
        return None, 0, [f"apksigner not found at {executable}; set PD_APKSIGNER"]
    output = result.stdout + result.stderr
    if result.returncode != 0:
        return None, 0, [f"{apk.name}: apksigner refused it: {output.strip()[-300:]}"]
    digests = sorted(
        {d.replace(":", "").lower() for d in SIGNER_LINE.findall(output)}
    )
    problems = []
    if len(digests) != 1:
        problems.append(f"{apk.name}: carries {len(digests)} signers; an allowlisted release has exactly one")
    if "Verified using v3 scheme (APK Signature Scheme v3): true" not in output:
        problems.append(f"{apk.name}: not v3-signed")
    return (digests[0] if digests else None), len(digests), problems


def staged_problems(directory: Path, allowed: dict[str, str]) -> list[str]:
    apks = sorted(directory.glob("*.apk"))
    if not apks:
        return [f"no APK to check in {directory}"]
    problems = []
    for apk in apks:
        package = apk.name.split("_")[0]
        signer, _, apk_problems = apk_signer(apk)
        problems.extend(apk_problems)
        expected = allowed.get(package)
        if expected is None:
            problems.append(f"{apk.name}: {package} is not in the signing allowlist")
        elif signer is not None and signer != expected:
            problems.append(
                f"{apk.name}: signed by {signer[:16]}…, allowlisted {expected[:16]}…"
            )
    return problems


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--allowlist", type=Path, default=ALLOWLIST)
    parser.add_argument("--pins", type=Path, help="an environment file pinning package=digest")
    parser.add_argument("--staged", type=Path, help="a staging directory of signed APKs")
    args = parser.parse_args(argv[1:])

    allowed, problems = load(args.allowlist)
    if allowed:
        problems += kotlin_map_problems(
            (ROOT / "android/app/src/main/java/com/jeffers/phonediary/update/SigningAllowlist.kt")
            .read_text(encoding="utf-8"),
            allowed,
        )
        problems += portal_pin_problems(
            (ROOT / "portal/src/lib/updates.js").read_text(encoding="utf-8"), allowed
        )
        if args.pins is not None:
            problems += pin_file_problems(args.pins.read_text(encoding="utf-8"), allowed)
        if args.staged is not None:
            problems += staged_problems(args.staged, allowed)

    for problem in problems:
        print(f"FAIL {problem}", file=sys.stderr)
    if not problems:
        print(f"signing allowlist: PASS ({len(allowed)} packages)")
    return 1 if problems else 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
