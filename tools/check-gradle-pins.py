#!/usr/bin/env python3
"""What `android/gradle/verification-metadata.xml` actually enforces (R12-SC-08).

The file is the supply-chain gate for every artifact Gradle resolves, and it is easy to
weaken without noticing: `<verify-metadata>false</verify-metadata>` turns the checksums
into decoration, an artifact added without a `<sha256>` is accepted unverified, and
`<verify-signatures>` has been `false` since the file was generated with no statement of
why — a setting nobody can read as a decision.

The last of those is the one this checker cannot flip on its own: most Android artifacts
are not PGP-signed, so requiring signatures refuses the whole dependency graph. What it can
require is that the choice is *written down* next to the setting, and that the parts that
are strong stay strong. `tools/test_check_gradle_pins.py` breaks each rule in turn to prove
the checker notices.
"""

from __future__ import annotations

import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
METADATA = ROOT / "android" / "gradle" / "verification-metadata.xml"
NAMESPACE = "{https://schema.gradle.org/dependency-verification}"
SHA256 = re.compile(r"^[0-9a-f]{64}$")
# A floor rather than a target: it is here so an empty or truncated file cannot pass, not to
# be updated every time a dependency is added.
MINIMUM_COMPONENTS = 300


def comments(text: str) -> list[str]:
    return re.findall(r"<!--(.*?)-->", text, re.DOTALL)


def problems(text: str) -> list[str]:
    found: list[str] = []
    try:
        root = ET.fromstring(text)
    except ET.ParseError as error:
        return [f"verification-metadata.xml does not parse: {error}"]

    configuration = root.find(f"{NAMESPACE}configuration")
    if configuration is None:
        return ["no <configuration> element"]
    verify_metadata = (configuration.findtext(f"{NAMESPACE}verify-metadata") or "").strip()
    if verify_metadata.lower() != "true":
        found.append("<verify-metadata> must be true — otherwise the checksums are decoration")

    verify_signatures = (configuration.findtext(f"{NAMESPACE}verify-signatures") or "").strip().lower()
    if verify_signatures not in {"true", "false"}:
        found.append("<verify-signatures> must be stated explicitly (true or false)")
    elif verify_signatures == "false":
        documented = [
            block for block in comments(text) if "PGP" in block and "verify-signatures" in block
        ]
        if not documented:
            found.append(
                "<verify-signatures> is false with no comment saying why; most Android "
                "artifacts carry no PGP signature, and the file has to say so next to the setting"
            )

    components = root.findall(f"{NAMESPACE}components/{NAMESPACE}component")
    if len(components) < MINIMUM_COMPONENTS:
        found.append(
            f"{len(components)} components pinned, fewer than the {MINIMUM_COMPONENTS} floor: "
            "the file looks truncated"
        )
    for component in components:
        name = f"{component.get('group')}:{component.get('name')}:{component.get('version')}"
        for artifact in component.findall(f"{NAMESPACE}artifact"):
            element = artifact.find(f"{NAMESPACE}sha256")
            value = (element.get("value") if element is not None else None) or ""
            if not SHA256.match(value.strip().lower()):
                found.append(f"{name}/{artifact.get('name')} has no usable sha256")
    return found


def main(argv: list[str]) -> int:
    path = Path(argv[1]) if len(argv) > 1 else METADATA
    found = problems(path.read_text(encoding="utf-8"))
    for problem in found:
        print(f"FAIL {problem}", file=sys.stderr)
    if not found:
        print(f"gradle pins: PASS ({path.name})")
    return 1 if found else 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
