#!/usr/bin/env python3
"""The shipped OEM catalogue, read the way the bench reads it.

`android/app/src/main/assets/oem-quirks.json` is a single source of truth: the phone draws
its battery steps from it, and the cross-OEM bench (`tools/test-device-owner-hil.sh`) takes
its regression matrix from it. Two consumers, one file, so a catalogue that drifts fails a
gate instead of shipping — the reason KB-W08-01A and KB-W10-02 both asked W11-03 to diff
what it tests against what shipped.

The schema is deliberately data-only. This module decides nothing about a phone; it says
which packages that vendor's image needs, which page its battery manager hides behind, and
which quirks the bench is expected to re-check on that vendor. `hil_probe.py` holds the
verdicts.

    python3 tools/hil/oem_matrix.py --check
    python3 tools/hil/oem_matrix.py --profile samsung

`--check` exits non-zero and names the entry when the catalogue is unusable: a blank step, a
vendor key the matcher can never hit, a duplicate quirk id, a package name that is not a
package name, or one of the bench's four vendors missing the baseline that gives the matrix
its teeth.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path

ASSET_NAME = "oem-quirks.json"

#: The vendors the HIL matrix must cover. `W11-03`'s plan names them; the bench refuses to
#: call itself a cross-OEM matrix if any of them has nothing to diff.
REQUIRED_VENDORS = ("google", "samsung", "motorola", "xiaomi")

#: What a quirk can assert. `package_state` means the bench reads the phone and passes
#: judgement; `note` means the bench prints it and asserts nothing, because the fact cannot
#: be observed from adb (a settings page's wording, a vendor's notification behaviour).
QUIRK_KINDS = ("package_state", "note")

PACKAGE_NAME = re.compile(r"^[a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z0-9_]+)+$")
COMPONENT_NAME = re.compile(r"^[a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z0-9_]+)+/[a-zA-Z0-9_.$]+$")


class CatalogueError(Exception):
    """The catalogue cannot be read or is not a schema-1 catalogue."""


@dataclass
class BatterySettings:
    label: str
    component: str = ""


@dataclass
class Quirk:
    id: str
    kind: str
    note: str
    package: str = ""


@dataclass
class Profile:
    key: str
    label: str
    steps: list[str] = field(default_factory=list)
    protected_packages: list[str] = field(default_factory=list)
    battery_settings: BatterySettings | None = None
    quirks: list[Quirk] = field(default_factory=list)


@dataclass
class Catalogue:
    schema: int
    default: Profile
    manufacturers: dict[str, Profile]

    def profile(self, manufacturer: str | None, brand: str | None = None) -> Profile | None:
        """The vendor profile for this phone, or None when the catalogue has never met it.

        Mirrors `OemQuirks.batteryFor`: manufacturer first, then brand, first word only and
        case-insensitive, because a Samsung phone reports "Samsung Electronics" and some
        images report an unhelpful manufacturer with a real brand. None — rather than the
        generic default — is what lets the bench say "this vendor is not in the catalogue"
        instead of quietly diffing nothing.
        """
        for value in (manufacturer, brand):
            key = _first_word(value)
            if key and key in self.manufacturers:
                return self.manufacturers[key]
        return None


def _first_word(value: str | None) -> str:
    if not value:
        return ""
    return value.strip().lower().split(" ", 1)[0]


def repo_root() -> Path:
    return Path(__file__).resolve().parents[2]


def default_asset() -> Path:
    return repo_root() / "android" / "app" / "src" / "main" / "assets" / ASSET_NAME


def parse(text: str, required_vendors: tuple[str, ...] = REQUIRED_VENDORS) -> Catalogue:
    """A schema-1 catalogue, or CatalogueError naming the first unusable thing."""
    try:
        raw = json.loads(text)
    except json.JSONDecodeError as error:
        raise CatalogueError(f"{ASSET_NAME} is not JSON: {error}") from None
    if not isinstance(raw, dict):
        raise CatalogueError(f"{ASSET_NAME} must be an object")
    schema = raw.get("schema")
    if schema != 1:
        raise CatalogueError(f"schema is {schema!r}; this build reads schema 1 and refuses a later one")
    default = _profile("default", raw.get("default"), required=True)
    manufacturers_raw = raw.get("manufacturers") or {}
    if not isinstance(manufacturers_raw, dict):
        raise CatalogueError("manufacturers must be an object")
    manufacturers = {
        key: _profile(key, value, required=True) for key, value in manufacturers_raw.items() if isinstance(key, str)
    }
    catalogue = Catalogue(schema=schema, default=default, manufacturers=manufacturers)
    problems = validate(catalogue, required_vendors)
    if problems:
        raise CatalogueError("; ".join(problems))
    return catalogue


def load(path: Path | None = None, required_vendors: tuple[str, ...] = REQUIRED_VENDORS) -> Catalogue:
    path = path or default_asset()
    try:
        return parse(path.read_text(encoding="utf-8"), required_vendors)
    except FileNotFoundError:
        raise CatalogueError(f"no catalogue at {path}") from None


def _profile(key: str, raw: object, required: bool) -> Profile:
    if not isinstance(raw, dict):
        if required:
            raise CatalogueError(f"{key}: entry must be an object")
        return Profile(key=key, label=key)
    label = _text(raw, "label")
    steps = raw.get("steps")
    profile = Profile(
        key=key,
        label=label,
        steps=[step for step in steps if isinstance(step, str)] if isinstance(steps, list) else [],
        protected_packages=[
            name for name in raw.get("protected_packages", []) if isinstance(name, str)
        ]
        if isinstance(raw.get("protected_packages", []), list)
        else [],
    )
    settings = raw.get("battery_settings")
    if isinstance(settings, dict):
        profile.battery_settings = BatterySettings(
            label=_text(settings, "label"),
            component=_text(settings, "component"),
        )
    quirks = raw.get("quirks")
    if isinstance(quirks, list):
        profile.quirks = [
            Quirk(
                id=_text(quirk, "id"),
                kind=_text(quirk, "kind"),
                note=_text(quirk, "note"),
                package=_text(quirk, "package"),
            )
            for quirk in quirks
            if isinstance(quirk, dict)
        ]
    return profile


def _text(raw: dict, key: str) -> str:
    """A string field, or "" — a catalogue with the wrong type is refused, not coerced."""
    value = raw.get(key)
    return value if isinstance(value, str) else ""


def validate(catalogue: Catalogue, required_vendors: tuple[str, ...] = REQUIRED_VENDORS) -> list[str]:
    """Everything wrong with a parsed catalogue, in the order a reader would fix it."""
    problems: list[str] = []
    if not catalogue.default.label.strip():
        problems.append("default: label is blank")
    if not catalogue.default.steps:
        problems.append("default: no steps")
    if any(not step.strip() for step in catalogue.default.steps):
        problems.append("default: a step is blank")

    seen: dict[str, str] = {}
    for key, profile in catalogue.manufacturers.items():
        if key != key.lower():
            problems.append(f"{key}: vendor keys are matched lowercase, so this entry can never be found")
        if not profile.label.strip():
            problems.append(f"{key}: label is blank")
        if not profile.steps:
            problems.append(f"{key}: no steps")
        if any(not step.strip() for step in profile.steps):
            problems.append(f"{key}: a step is blank")
        duplicates = {name for name in profile.protected_packages if profile.protected_packages.count(name) > 1}
        for name in sorted(duplicates):
            problems.append(f"{key}: protected package {name} is listed twice")
        for name in profile.protected_packages:
            if not PACKAGE_NAME.match(name):
                problems.append(f"{key}: {name!r} is not a package name")
        if profile.battery_settings is not None:
            if not profile.battery_settings.label.strip():
                problems.append(f"{key}: battery_settings has no label")
            component = profile.battery_settings.component
            if component and not COMPONENT_NAME.match(component):
                problems.append(f"{key}: battery_settings component {component!r} is not package/class")
        for quirk in profile.quirks:
            if not quirk.id.strip():
                problems.append(f"{key}: a quirk has no id")
                continue
            if quirk.id in seen:
                problems.append(f"{key}: quirk id {quirk.id} is already used by {seen[quirk.id]}")
            seen[quirk.id] = key
            if quirk.kind not in QUIRK_KINDS:
                problems.append(f"{key}: quirk {quirk.id} has kind {quirk.kind!r}, expected one of {QUIRK_KINDS}")
            if not quirk.note.strip():
                problems.append(f"{key}: quirk {quirk.id} has no note")
            if quirk.kind == "package_state" and not PACKAGE_NAME.match(quirk.package):
                problems.append(f"{key}: quirk {quirk.id} asserts a package state but names no package")

    for vendor in required_vendors:
        profile = catalogue.manufacturers.get(vendor)
        if profile is None:
            problems.append(f"{vendor}: the bench matrix requires this vendor and the catalogue has no entry")
            continue
        if not profile.protected_packages:
            problems.append(f"{vendor}: no protected packages, so the bench would diff nothing on a {profile.label}")
        if profile.battery_settings is None:
            problems.append(f"{vendor}: no battery_settings page")
        if not profile.quirks:
            problems.append(f"{vendor}: no quirks, so the matrix has nothing to regress")
    return problems


def check(path: Path | None = None, required_vendors: tuple[str, ...] = REQUIRED_VENDORS) -> int:
    asset = path or default_asset()
    try:
        catalogue = load(asset, required_vendors)
    except CatalogueError as error:
        print(f"OEM catalogue: FAIL — {error}", file=sys.stderr)
        return 1
    count = len(catalogue.manufacturers)
    quirks = sum(len(profile.quirks) for profile in catalogue.manufacturers.values())
    print(
        f"OEM catalogue: PASS — {asset.name} schema {catalogue.schema}, {count} vendor(s), "
        f"{quirks} quirk(s), matrix covers {', '.join(required_vendors)}"
    )
    return 0


def describe(profile: Profile | None, catalogue: Catalogue) -> str:
    """A short human reading of one vendor, for the bench's log and for support."""
    if profile is None:
        return f"not in {ASSET_NAME}: the phone shows the generic steps ({catalogue.default.label})"
    lines = [f"{profile.label} ({profile.key})"]
    if profile.battery_settings:
        lines.append(f"  battery page: {profile.battery_settings.label}")
    for name in profile.protected_packages:
        lines.append(f"  protect: {name}")
    for quirk in profile.quirks:
        lines.append(f"  quirk {quirk.id} [{quirk.kind}]: {quirk.note}")
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Read or validate the shipped OEM quirk catalogue.")
    parser.add_argument("--asset", default=None, help=f"default: android/app/src/main/assets/{ASSET_NAME}")
    parser.add_argument("--check", action="store_true", help="validate the catalogue and exit non-zero when unusable")
    parser.add_argument("--profile", metavar="MANUFACTURER", help="print the profile a phone with this manufacturer gets")
    parser.add_argument("--brand", default=None, help="used when the manufacturer is not listed")
    parser.add_argument("--require-vendor", action="append", default=None, metavar="VENDOR")
    parser.add_argument("--json", action="store_true", help="print the profile as JSON")
    args = parser.parse_args(argv)

    asset = Path(args.asset) if args.asset else default_asset()
    if args.check:
        required = tuple(args.require_vendor) if args.require_vendor else REQUIRED_VENDORS
        return check(asset, required)
    try:
        catalogue = load(asset)
    except CatalogueError as error:
        print(f"hil: {error}", file=sys.stderr)
        return 1
    if args.profile:
        profile = catalogue.profile(args.profile, args.brand)
        if args.json:
            payload = (
                {
                    "key": profile.key,
                    "label": profile.label,
                    "protected_packages": profile.protected_packages,
                    "battery_settings": profile.battery_settings.__dict__ if profile.battery_settings else None,
                    "quirks": [quirk.__dict__ for quirk in profile.quirks],
                }
                if profile
                else None
            )
            print(json.dumps(payload, indent=2, sort_keys=True))
        else:
            print(describe(profile, catalogue))
        return 0
    parser.print_help()
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
