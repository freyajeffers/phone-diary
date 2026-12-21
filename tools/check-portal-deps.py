#!/usr/bin/env python3
"""The portal's dependency pins, as one readable rule set (R12-SC-02).

`portal/package.json` declares Playwright exactly, but an exact declaration only
means something if the lockfile agrees with it: `npm ci` installs what the lockfile
resolves, and the Chromium revision the visual goldens were recorded against is
chosen by that installed version, not by the string in `package.json`. A lockfile
edited to a different Playwright (by hand, by a merge, or by a tool that rewrote
one entry and not its siblings) would install a different browser and compare new
pixels against old goldens.

So the pin is checked where it actually takes effect:

  * `@playwright/test` is declared with no range operator;
  * every Playwright package in the lockfile (`@playwright/test`, `playwright`,
    `playwright-core`, at any depth) is exactly that version, and the dependency
    edges between them agree;
  * each one resolves from the public registry with a sha512 integrity hash;
  * the lockfile's root entry still declares what `package.json` declares (the
    condition `npm ci` refuses on);
  * `portal/.npmrc` sets `ignore-scripts=true`, so an install in this directory
    never runs a dependency's lifecycle script even outside CI.

`tools/test_check_portal_deps.py` breaks each rule in turn to prove this notices.
"""

from __future__ import annotations

import json
import re
import sys
from pathlib import Path
from urllib.parse import urlparse

ROOT = Path(__file__).resolve().parents[1]
PORTAL = ROOT / "portal"
PACKAGE = PORTAL / "package.json"
LOCKFILE = PORTAL / "package-lock.json"
NPMRC = PORTAL / ".npmrc"

PLAYWRIGHT_FAMILY = ("@playwright/test", "playwright", "playwright-core")
EXACT = re.compile(r"^\d+\.\d+\.\d+$")
REGISTRY_HOST = "registry.npmjs.org"


def _load(text: str, label: str) -> dict:
    try:
        loaded = json.loads(text)
    except json.JSONDecodeError as error:
        raise ValueError(f"{label} does not parse: {error}") from error
    if not isinstance(loaded, dict):
        raise ValueError(f"{label} is not a JSON object")
    return loaded


def _npmrc_sets_ignore_scripts(text: str) -> bool:
    for line in text.splitlines():
        line = line.strip()
        if not line or line.startswith(("#", ";")):
            continue
        key, _, value = line.partition("=")
        if key.strip().lower() == "ignore-scripts":
            return value.strip().lower() in {"true", "1"}
    return False


def _playwright_entries(packages: dict) -> dict[str, list[tuple[str, dict]]]:
    """Every lockfile entry for a Playwright package, at any nesting depth."""
    found: dict[str, list[tuple[str, dict]]] = {name: [] for name in PLAYWRIGHT_FAMILY}
    for key, entry in packages.items():
        if not key or not isinstance(entry, dict):
            continue
        for name in PLAYWRIGHT_FAMILY:
            if key == f"node_modules/{name}" or key.endswith(f"/node_modules/{name}"):
                found[name].append((key, entry))
    return found


def problems(package_text: str, lock_text: str, npmrc_text: str) -> list[str]:
    found: list[str] = []

    if not _npmrc_sets_ignore_scripts(npmrc_text):
        found.append(
            "portal/.npmrc must set ignore-scripts=true: an install in this directory "
            "must not run a dependency's lifecycle script either"
        )

    try:
        package = _load(package_text, "portal/package.json")
        lock = _load(lock_text, "portal/package-lock.json")
    except ValueError as error:
        return found + [str(error)]

    declared = package.get("devDependencies") or {}
    pin = declared.get("@playwright/test")
    if pin is None:
        return found + ["portal/package.json does not declare @playwright/test"]
    if not EXACT.fullmatch(str(pin)):
        return found + [
            f"@playwright/test must be an exact version, got {pin!r}: a range lets the "
            "installed browser differ from the one the goldens were recorded against"
        ]

    if not isinstance(lock.get("lockfileVersion"), int) or lock["lockfileVersion"] < 2:
        found.append("portal/package-lock.json must be lockfileVersion 2 or newer")
    packages = lock.get("packages")
    if not isinstance(packages, dict) or not packages:
        return found + ["portal/package-lock.json has no `packages` map to check"]

    root_entry = packages.get("") or {}
    for section in ("dependencies", "devDependencies"):
        wanted = package.get(section) or {}
        recorded = root_entry.get(section) or {}
        for name in sorted(set(wanted) | set(recorded)):
            if wanted.get(name) != recorded.get(name):
                found.append(
                    f"lockfile root {section}[{name!r}] is {recorded.get(name)!r} but "
                    f"package.json says {wanted.get(name)!r}: npm ci will refuse this pair"
                )

    entries = _playwright_entries(packages)
    for name in PLAYWRIGHT_FAMILY:
        if not entries[name]:
            found.append(f"portal/package-lock.json has no entry for {name}")
            continue
        for key, entry in entries[name]:
            version = entry.get("version")
            if version != pin:
                found.append(
                    f"{key} resolves {name} {version!r}, not the pinned {pin!r}: the "
                    "installed browser would not be the one the goldens were recorded against"
                )
            integrity = str(entry.get("integrity") or "")
            if not integrity.startswith("sha512-"):
                found.append(f"{key} has no sha512 integrity hash")
            resolved = str(entry.get("resolved") or "")
            if urlparse(resolved).hostname != REGISTRY_HOST:
                found.append(f"{key} does not resolve from {REGISTRY_HOST}: {resolved!r}")

    edges = {
        ("@playwright/test", "playwright"): (packages.get("node_modules/@playwright/test") or {}).get(
            "dependencies"
        ),
        ("playwright", "playwright-core"): (packages.get("node_modules/playwright") or {}).get(
            "dependencies"
        ),
    }
    for (parent, child), dependencies in edges.items():
        wanted = (dependencies or {}).get(child)
        if wanted != pin:
            found.append(
                f"{parent} requires {child} {wanted!r} in the lockfile, not the pinned {pin!r}"
            )

    return found


def main(argv: list[str]) -> int:
    package = Path(argv[1]) if len(argv) > 1 else PACKAGE
    lockfile = Path(argv[2]) if len(argv) > 2 else LOCKFILE
    npmrc = Path(argv[3]) if len(argv) > 3 else NPMRC
    found = problems(
        package.read_text(encoding="utf-8"),
        lockfile.read_text(encoding="utf-8"),
        npmrc.read_text(encoding="utf-8") if npmrc.exists() else "",
    )
    for problem in found:
        print(f"FAIL {problem}", file=sys.stderr)
    if not found:
        pin = json.loads(package.read_text(encoding="utf-8"))["devDependencies"]["@playwright/test"]
        print(f"portal deps: PASS (@playwright/test {pin} pinned exactly, lockfile agrees)")
    return 1 if found else 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
