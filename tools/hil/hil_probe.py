#!/usr/bin/env python3
"""The decision half of the 10-second USB hardware-in-the-loop (HIL) bench.

`tools/test-device-owner-hil.sh` does the device I/O: one multiplexed `adb shell` call,
seven markers, seven probes. This module turns that capture into facts and verdicts.

Why the split. A bench whose rules live inside a shell script can only be tested on a
phone, which is exactly what a bench is supposed to replace when one is not attached.
Everything that decides PASS, FAIL, WARN or UNKNOWN is here and runs against fixtures in
`tools/fixtures/hil/`, so a rule change is provable in CI and a real capture can be replayed
offline (`--from-capture`) after the phone has gone home.

Three rules this file keeps, because a bench that gets them wrong is worse than none:

1. **Absence is not evidence.** A PASS is only ever written from text that was read. Every
   probe that could not be read becomes UNKNOWN, and UNKNOWN is an exit code of its own
   (3), not a quiet green.
2. **A FAIL names a fact and its evidence.** "no_factory_reset is missing" is a failure
   because the phone printed a restriction list that did not contain it. If the phone
   printed no restriction list at all, that is UNKNOWN — `dumpsys` output differs between
   OEM images and releases, and guessing would hold a correct phone responsible for a dump
   this bench cannot parse.
3. **The OEM matrix is shipped data.** The catalogue in
   `android/app/src/main/assets/oem-quirks.json` is what the phone reads, so the bench reads
   the same file: a stale catalogue fails the run instead of shipping (the reason W08-01A
   and W10-02 both asked for this).

Run it by hand against a saved capture:

    python3 tools/hil/hil_probe.py --capture /tmp/capture.txt --tier device-owner

Exit codes: 0 every check passed (warnings allowed), 1 a check failed, 2 usage error,
3 nothing failed but at least one required fact could not be read.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from dataclasses import dataclass, field, replace
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import oem_matrix  # noqa: E402  (same directory; the script is run as a file)

PACKAGE = "com.jeffers.phonediary"
ADMIN = f"{PACKAGE}.admin.PhoneDiaryAdmin"
#: `DeviceOwnerDecision.AFFILIATION_ID`. The bench checks it only when asked to, because an
#: ordinary install has no affiliation at all.
AFFILIATION = "phonediary-primary"

#: Verdicts, in the order the report prints them. SKIP means "this tier does not ask".
PASS, FAIL, WARN, SKIP, UNKNOWN = "PASS", "FAIL", "WARN", "SKIP", "UNKNOWN"

#: What the bench reads. The shell writes a `@@ PD-HIL <probe> @@` marker before each.
#: `meta` is the bench's own bookkeeping (elapsed time, serial) rather than device output;
#: it is in the capture so a saved capture replays with the timing it was taken at.
PROBES = (
    "meta",
    "identity",
    "device_policy",
    "connectivity",
    "packages",
    "appops",
    "listeners",
    "jobscheduler",
)

#: The restriction this app always sets, whatever hardening profile the parent chose
#: (`DeviceOwnerDecision.restrictions` starts every profile with it). The full set depends
#: on the profile, so the bench asserts this one and reports the rest.
ALWAYS_RESTRICTION = "no_config_date_time"

#: The restrictions Phone Diary can set. Used to decide whether a dump printed a
#: restriction list at all — a `dumpsys` that only ever names these is readable, and one
#: that names none of them is not evidence that nothing is set.
RESTRICTION_VOCABULARY = frozenset(
    {
        "no_config_date_time",
        "no_safe_boot",
        "no_add_user",
        "no_remove_user",
        "no_install_unknown_sources_globally",
        "no_debugging_features",
        "no_factory_reset",
        "no_config_private_dns",
        "no_config_vpn",
        "no_config_tethering",
        "no_add_wifi_config",
        "no_airplane_mode",
        "no_data_roaming",
        "no_config_mobile_networks",
        "no_config_location",
        "no_bluetooth",
        "no_uninstall_apps",
        "disallow_config_private_dns",
    }
)

#: Android's `UserHandle` state codes that mean "present but not usable".
_DISABLED_STATES = {-1: "default", 0: "default", 1: "enabled", 2: "disabled", 3: "disabled-user", 4: "disabled-until-used"}

#: `am get-standby-bucket` numbers. Reported, never a verdict on their own: the bucket moves
#: with use, and a phone that was just installed is legitimately rare.
STANDBY_BUCKETS = {5: "exempted", 10: "active", 20: "working_set", 30: "frequent", 40: "rare", 45: "restricted", 50: "never"}

MARKER = "@@ PD-HIL {} @@"


class UsageError(Exception):
    """The bench was asked for something it cannot do (exit code 2)."""


@dataclass
class Check:
    id: str
    probe: str
    title: str
    verdict: str
    detail: str


@dataclass
class Options:
    tier: str = "auto"  # auto | device-owner | ordinary
    allow_debug: bool = False
    expect_restriction: tuple[str, ...] = ()
    expect_private_dns: str | None = None
    expect_affiliation: str | None = None
    expect_uninstall_block: bool = True
    read_ms: int | None = None
    budget_ms: int = 10_000
    notes: list[str] = field(default_factory=list)


# --------------------------------------------------------------------------- capture


def split_capture(text: str) -> dict[str, str]:
    """The seven probe sections, by name.

    Unknown markers are ignored rather than refused: a phone that printed something this
    build does not know about is not a broken phone, and the sections it did print are still
    worth reading. A missing section becomes "" and its checks come out UNKNOWN.
    """
    sections: dict[str, list[str]] = {}
    current: str | None = None
    for line in text.splitlines():
        stripped = line.strip()
        if stripped.startswith("@@ PD-HIL ") and stripped.endswith(" @@"):
            name = stripped[len("@@ PD-HIL ") : -len(" @@")].strip()
            current = name if name in PROBES else None
            if current is not None:
                sections.setdefault(current, [])
            continue
        if current is not None:
            sections[current].append(line)
    return {probe: "\n".join(sections.get(probe, [])) for probe in PROBES}


def _key_values(section: str) -> dict[str, str]:
    """The `key=value` lines the shell writes for a probe it has already labelled."""
    values: dict[str, str] = {}
    for line in section.splitlines():
        if "=" not in line:
            continue
        key, _, value = line.partition("=")
        key = key.strip()
        if key and re.fullmatch(r"[a-z0-9_.]+", key):
            values[key] = value.strip()
    return values


# --------------------------------------------------------------------------- parsers


@dataclass
class Identity:
    manufacturer: str = ""
    brand: str = ""
    model: str = ""
    device: str = ""
    sdk: int | None = None
    release: str = ""
    fingerprint: str = ""
    build_type: str = ""
    build_tags: str = ""
    version_name: str = ""
    version_code: str = ""
    target_sdk: int | None = None
    flags: set[str] = field(default_factory=set)
    installed: bool | None = None
    hidden: bool | None = None
    suspended: bool | None = None
    enabled_state: int | None = None

    @property
    def readable(self) -> bool:
        return bool(self.manufacturer and self.model and self.sdk)


def parse_identity(section: str) -> Identity:
    values = _key_values(section)
    identity = Identity(
        manufacturer=values.get("manufacturer", ""),
        brand=values.get("brand", ""),
        model=values.get("model", ""),
        device=values.get("device", ""),
        release=values.get("release", ""),
        fingerprint=values.get("fingerprint", ""),
        build_type=values.get("build_type", ""),
        build_tags=values.get("build_tags", ""),
        version_name=values.get("version_name", ""),
        version_code=values.get("version_code", ""),
    )
    if values.get("sdk", "").isdigit():
        identity.sdk = int(values["sdk"])
    if values.get("target_sdk", "").isdigit():
        identity.target_sdk = int(values["target_sdk"])
    identity.flags = {flag for flag in values.get("package_flags", "").replace(",", " ").split() if flag}
    state = values.get("package_user_state", "")
    installed = _bool_field(state, "installed")
    hidden = _bool_field(state, "hidden")
    suspended = _bool_field(state, "suspended")
    identity.installed = installed
    identity.hidden = hidden
    identity.suspended = suspended
    enabled = re.search(r"enabled=(-?\d+)", state)
    if enabled:
        identity.enabled_state = int(enabled.group(1))
    return identity


def _bool_field(text: str, name: str) -> bool | None:
    match = re.search(rf"\b{name}=(\w+)", text)
    if not match:
        return None
    return match.group(1).lower() == "true"


@dataclass
class PackageState:
    package: str
    installed: bool | None = None
    hidden: bool | None = None
    suspended: bool | None = None
    enabled_state: int | None = None

    @property
    def usable(self) -> bool | None:
        """None when the dump did not say (#1: absence is not evidence)."""
        facts = (self.installed, self.hidden, self.suspended)
        if any(fact is None for fact in facts):
            return None
        if not self.installed or self.hidden or self.suspended:
            return False
        return self.enabled_state not in (2, 3, 4)


def parse_packages(section: str) -> dict[str, PackageState]:
    """Every package `dumpsys package packages` printed, with its user-0 state."""
    packages: dict[str, PackageState] = {}
    current: PackageState | None = None
    for line in section.splitlines():
        header = re.search(r"Package \[([^\]]+)\]", line)
        if header:
            current = packages.setdefault(header.group(1), PackageState(header.group(1)))
            continue
        if current is None:
            continue
        user = re.search(r"User (\d+):", line)
        if not user or user.group(1) != "0":
            continue
        current.installed = _bool_field(line, "installed")
        current.hidden = _bool_field(line, "hidden")
        current.suspended = _bool_field(line, "suspended")
        enabled = re.search(r"enabled=(-?\d+)", line)
        if enabled:
            current.enabled_state = int(enabled.group(1))
    return packages


@dataclass
class PolicyFacts:
    owners_text: str = ""
    admins_text: str = ""
    policy_text: str = ""
    owner_flags: set[str] = field(default_factory=set)
    affiliation_ids: set[str] = field(default_factory=set)
    restrictions: set[str] = field(default_factory=set)
    restrictions_readable: bool = False
    uninstall_blocked: bool | None = None
    user_control_packages: set[str] = field(default_factory=set)
    user_control_readable: bool = False
    active_admins: set[str] = field(default_factory=set)

    @property
    def owner_package(self) -> str:
        """The Device Owner's package, from `dpm list-owners` or the policy dump's own block.

        `dpm list-owners` is authoritative when it names an admin. Otherwise the *Device
        Owner block* is read rather than the whole dump, because `dumpsys device_policy` also
        prints every other admin's component, and taking the first one in the file would
        attribute somebody else's admin to the owner.
        """
        if "DeviceOwner" in self.owners_text:
            match = re.search(r"ComponentInfo\{([^/}]+)/", self.owners_text)
            if match:
                return match.group(1).strip()
        block = _device_owner_block(self.policy_text)
        match = re.search(r"ComponentInfo\{([^/}]+)/", block) or re.search(
            r"^\s*package=(\S+)", block, re.MULTILINE
        )
        if match:
            return match.group(1).strip()
        return ""

    @property
    def has_owner(self) -> bool:
        if re.search(r"no owner", self.owners_text, re.IGNORECASE):
            return False
        return bool(self.owner_package)


def _device_owner_block(text: str) -> str:
    """The lines of `dumpsys device_policy` that belong to the Device Owner entry."""
    lines = text.splitlines()
    for index, line in enumerate(lines):
        if "Device Owner:" not in line or "admin=" in line:
            continue
        indent = len(line) - len(line.lstrip())
        block = [line]
        for following in lines[index + 1 :]:
            stripped = following.strip()
            if not stripped:
                continue
            deeper = len(following) - len(following.lstrip()) > indent
            if not deeper:
                break
            block.append(following)
        return "\n".join(block)
    return ""


def parse_device_policy(section: str) -> PolicyFacts:
    facts = PolicyFacts()
    block: str | None = None
    blocks: dict[str, list[str]] = {}
    for line in section.splitlines():
        stripped = line.strip()
        if stripped in ("owners:", "admins:", "policy:"):
            block = stripped[:-1]
            blocks.setdefault(block, [])
            continue
        if block is not None:
            blocks[block].append(line)
    facts.owners_text = "\n".join(blocks.get("owners", []))
    facts.admins_text = "\n".join(blocks.get("admins", []))
    facts.policy_text = "\n".join(blocks.get("policy", []))

    for match in re.finditer(r"ComponentInfo\{([^/}]+)/[^}]*\}((?:,[A-Za-z_]+)*)", facts.owners_text):
        facts.owner_flags |= {flag for flag in match.group(2).split(",") if flag}
    affiliation = re.search(r"affiliation(?:Ids)?\s*=\s*\{?\[?([^\]}\n]*)", facts.policy_text, re.IGNORECASE)
    if affiliation:
        facts.affiliation_ids = {
            part.strip().strip('"') for part in re.split(r"[,\s]+", affiliation.group(1)) if part.strip().strip('"')
        }

    tokens = {token.lower() for token in re.findall(r"[a-z][a-z0-9_]{3,}", facts.policy_text)}
    facts.restrictions = tokens & RESTRICTION_VOCABULARY
    facts.restrictions_readable = bool(facts.restrictions)

    blocked = re.search(r"(?im)^.*uninstall[_ ]?blocked.*$", facts.policy_text)
    if blocked:
        line = blocked.group(0)
        facts.uninstall_blocked = PACKAGE in line
    user_control = re.search(r"(?im)^.*user[_ ]?control[_ ]?disabled[_ ]?packages.*$", facts.policy_text)
    if user_control:
        facts.user_control_readable = True
        facts.user_control_packages = set(re.findall(r"[a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z0-9_]+)+", user_control.group(0)))

    # `dumpsys deviceadmin` prints `AdminInfo{<hash> pkg/.Class userId=0}` and the policy dump
    # prints `ComponentInfo{pkg/cls}`; both are a component reference, and an ordinary-install
    # check that only understood one of them would report "no admins" for a phone that has one.
    facts.active_admins = {
        match.group(1) for match in re.finditer(r"\b([a-z][\w]*(?:\.[\w]+)+)/([A-Za-z0-9_.$]+)", facts.admins_text)
    }
    return facts


def parse_connectivity(section: str) -> dict[str, str]:
    return _key_values(section)


def parse_appops(section: str) -> dict[str, str]:
    values = _key_values(section)
    for line in section.splitlines():
        match = re.match(r"\s*([A-Z_]+):\s*([a-z]+)", line)
        if match:
            values.setdefault(match.group(1).lower(), match.group(2))
    return values


def parse_listeners(section: str) -> set[str]:
    values = _key_values(section)
    raw = values.get("enabled", section.strip())
    packages: set[str] = set()
    for entry in raw.split(":"):
        entry = entry.strip()
        if not entry:
            continue
        packages.add(entry.split("/", 1)[0])
    return packages


def parse_jobscheduler(section: str) -> dict[str, str]:
    return _key_values(section)


# --------------------------------------------------------------------------- checks


def _tier_of(policy: PolicyFacts, requested: str) -> str:
    """Which tier this phone is in, or "unknown" when the dump did not say.

    An unreadable owner list must not be read as "no owner": that would put an unreadable
    phone in the ordinary tier and SKIP the four checks that would have caught it, which is
    exactly the false green this bench is supposed to make impossible.
    """
    if requested in ("device-owner", "ordinary"):
        return requested
    if policy.has_owner:
        return "device-owner"
    if re.search(r"no owner", policy.owners_text, re.IGNORECASE):
        return "ordinary"
    return "unknown"


def analyse(
    capture: str,
    options: Options,
    catalogue: oem_matrix.Catalogue | None = None,
) -> tuple[list[Check], dict[str, object]]:
    """Facts and verdicts for one capture. Pure: no clock, no device, no network."""
    sections = split_capture(capture)
    meta = _key_values(sections["meta"])
    if options.read_ms is None and meta.get("read_ms", "").isdigit():
        # A saved capture carries the timing it was taken at. `replace` rather than an
        # attribute write keeps the caller's Options unchanged, so two analyses in one
        # process cannot inherit each other's timing.
        options = replace(options, read_ms=int(meta["read_ms"]))
    identity = parse_identity(sections["identity"])
    policy = parse_device_policy(sections["device_policy"])
    connectivity = parse_connectivity(sections["connectivity"])
    packages = parse_packages(sections["packages"])
    appops = parse_appops(sections["appops"])
    listeners = parse_listeners(sections["listeners"])
    job = parse_jobscheduler(sections["jobscheduler"])
    tier = _tier_of(policy, options.tier)

    checks: list[Check] = []

    def add(check_id: str, probe: str, title: str, verdict: str, detail: str) -> None:
        checks.append(Check(check_id, probe, title, verdict, detail))

    # HIL-01 identity. Everything else is meaningless without it, so it is checked first.
    if identity.readable:
        add(
            "HIL-01",
            "identity",
            "The phone identifies itself",
            PASS,
            f"{identity.manufacturer} {identity.model}, Android {identity.release} (API {identity.sdk})",
        )
    else:
        add(
            "HIL-01",
            "identity",
            "The phone identifies itself",
            UNKNOWN,
            "manufacturer/model/sdk were not all readable; re-run with --verbose and check `adb shell getprop`",
        )

    # HIL-02 the app is installed here, at a version the report can name.
    if identity.version_name or identity.version_code:
        add(
            "HIL-02",
            "identity",
            "Phone Diary is installed",
            PASS,
            f"{identity.version_name or '?'} ({identity.version_code or '?'})",
        )
    elif identity.readable:
        add(
            "HIL-02",
            "identity",
            "Phone Diary is installed",
            FAIL,
            f"{PACKAGE} did not answer `dumpsys package`; this phone has no Phone Diary or another package owns the name",
        )
    else:
        add("HIL-02", "identity", "Phone Diary is installed", UNKNOWN, "no package dump to read")

    # HIL-03 the artefact is an installable product build. A test-only or debuggable APK on
    # a family phone is the failure DPC-05 exists for, and it looks identical from the UI.
    debug_flags = identity.flags & {"DEBUGGABLE", "TEST_ONLY"}
    if not identity.flags:
        add("HIL-03", "identity", "The build is a release build", UNKNOWN, "package flags were not printed")
    elif debug_flags and not options.allow_debug:
        add(
            "HIL-03",
            "identity",
            "The build is a release build",
            FAIL,
            f"flags carry {', '.join(sorted(debug_flags))}; a release build must carry neither",
        )
    elif debug_flags:
        add(
            "HIL-03",
            "identity",
            "The build is a release build",
            SKIP,
            f"--allow-debug: flags carry {', '.join(sorted(debug_flags))}",
        )
    else:
        add("HIL-03", "identity", "The build is a release build", PASS, "no DEBUGGABLE or TEST_ONLY flag")

    # HIL-04 the tier this phone is in, and the owner fact that defines it.
    if tier == "unknown":
        add(
            "HIL-04",
            "device_policy",
            "The tier is readable",
            UNKNOWN,
            "neither an owner nor an explicit 'no owner' was printed, so this phone cannot be "
            "placed in the Device Owner or the ordinary-install tier",
        )
    elif tier == "device-owner":
        owner = policy.owner_package
        if owner == PACKAGE and ("DeviceOwner" in policy.owner_flags or not policy.owner_flags):
            detail = f"{PACKAGE} is the Device Owner"
            if policy.owner_flags:
                detail += f" ({', '.join(sorted(policy.owner_flags))})"
            add("HIL-04", "device_policy", "Device Owner is Phone Diary", PASS, detail)
        elif owner:
            add(
                "HIL-04",
                "device_policy",
                "Device Owner is Phone Diary",
                FAIL,
                f"the Device Owner is {owner}, not {PACKAGE}",
            )
        elif policy.owners_text.strip():
            add(
                "HIL-04",
                "device_policy",
                "Device Owner is Phone Diary",
                FAIL,
                "`dpm list-owners` reported no owner; this handset is in the ordinary-install tier",
            )
        else:
            add("HIL-04", "device_policy", "Device Owner is Phone Diary", UNKNOWN, "no owner list was printed")
    else:
        # The ordinary-install claim in docs/13 §24.6: no owner, and no admin until the child
        # accepts the offer. An ordinary install that quietly carries an active admin is a
        # different product from the one the portal describes.
        other_admins = policy.active_admins - {PACKAGE}
        if policy.has_owner:
            add(
                "HIL-04",
                "device_policy",
                "No Device Owner on an ordinary install",
                FAIL,
                f"{policy.owner_package} holds Device Owner; run the bench with --tier device-owner",
            )
        elif re.search(r"no owner", policy.owners_text, re.IGNORECASE):
            if not policy.admins_text.strip():
                add(
                    "HIL-04",
                    "device_policy",
                    "No Device Owner on an ordinary install",
                    PASS,
                    "`dpm list-owners` reports no owner (active-admin state not printed)",
                )
            elif other_admins:
                add(
                    "HIL-04",
                    "device_policy",
                    "No Device Owner on an ordinary install",
                    FAIL,
                    f"no owner, but {', '.join(sorted(other_admins))} holds an active admin",
                )
            elif policy.active_admins:
                add(
                    "HIL-04",
                    "device_policy",
                    "No Device Owner on an ordinary install",
                    PASS,
                    "no owner; the only admin is Phone Diary's own (the §24.4 offer was accepted)",
                )
            else:
                add(
                    "HIL-04",
                    "device_policy",
                    "No Device Owner on an ordinary install",
                    PASS,
                    "no owner and no active admin (§24.6's '0 until the child accepts')",
                )
        else:
            add(
                "HIL-04",
                "device_policy",
                "No Device Owner on an ordinary install",
                UNKNOWN,
                "no owner list was printed",
            )

    # HIL-05 affiliation: what makes two phones one family in Android's own terms.
    if tier == "unknown":
        add("HIL-05", "device_policy", "The owner is affiliated", UNKNOWN, "the tier itself is unreadable")
    elif tier != "device-owner":
        add("HIL-05", "device_policy", "The owner is affiliated", SKIP, "ordinary install: no affiliation exists")
    elif "Affiliated" in policy.owner_flags and not options.expect_affiliation:
        add(
            "HIL-05",
            "device_policy",
            "The owner is affiliated",
            PASS,
            f"owner flags: {', '.join(sorted(policy.owner_flags))}"
            + (f"; ids {sorted(policy.affiliation_ids)}" if policy.affiliation_ids else ""),
        )
    elif options.expect_affiliation and options.expect_affiliation in policy.affiliation_ids:
        add(
            "HIL-05",
            "device_policy",
            "The owner is affiliated",
            PASS,
            f"affiliation id {options.expect_affiliation} present",
        )
    elif "Affiliated" not in policy.owner_flags and policy.owner_flags:
        add(
            "HIL-05",
            "device_policy",
            "The owner is affiliated",
            FAIL,
            f"owner flags are {', '.join(sorted(policy.owner_flags))}; expected Affiliated",
        )
    else:
        add(
            "HIL-05",
            "device_policy",
            "The owner is affiliated",
            UNKNOWN,
            "the owner list did not print its flags; try `adb shell dpm list-owners`",
        )

    # HIL-06 restrictions. Only `no_config_date_time` is universal; the rest follow the
    # parent's hardening profile, so they are reported rather than demanded.
    if tier == "unknown":
        add("HIL-06", "device_policy", "The core restriction is set", UNKNOWN, "the tier itself is unreadable")
    elif tier != "device-owner":
        add("HIL-06", "device_policy", "The core restriction is set", SKIP, "ordinary install: no restrictions")
    elif not policy.restrictions_readable:
        add(
            "HIL-06",
            "device_policy",
            "The core restriction is set",
            UNKNOWN,
            "this build printed no restriction list; check with `adb shell dpm` rather than reading a "
            "silence as 'nothing is set'",
        )
    else:
        missing = [name for name in (ALWAYS_RESTRICTION,) + tuple(options.expect_restriction) if name not in policy.restrictions]
        observed = ", ".join(sorted(policy.restrictions))
        if missing:
            add(
                "HIL-06",
                "device_policy",
                "The core restriction is set",
                FAIL,
                f"missing {', '.join(missing)}; the phone reports {observed}",
            )
        else:
            add("HIL-06", "device_policy", "The core restriction is set", PASS, observed)

    # HIL-07 uninstall blocked and user control disabled. Both are the "the child cannot just
    # remove it" half of §24; `dumpsys` does not always print them, so an unreadable value is
    # UNKNOWN and never a FAIL.
    if tier == "unknown":
        add(
            "HIL-07",
            "device_policy",
            "The app cannot be uninstalled by the child",
            UNKNOWN,
            "the tier itself is unreadable",
        )
    elif tier != "device-owner":
        add("HIL-07", "device_policy", "The app cannot be uninstalled by the child", SKIP, "ordinary install")
    elif policy.uninstall_blocked is True and (not options.expect_uninstall_block):
        add("HIL-07", "device_policy", "The app cannot be uninstalled by the child", WARN, "uninstall is blocked")
    elif policy.uninstall_blocked is True:
        extra = ""
        if policy.user_control_readable:
            extra = (
                "; user control disabled for " + ", ".join(sorted(policy.user_control_packages))
                if PACKAGE in policy.user_control_packages
                else f"; user control list does not name {PACKAGE}"
            )
        add("HIL-07", "device_policy", "The app cannot be uninstalled by the child", PASS, "uninstall is blocked" + extra)
    elif policy.uninstall_blocked is False:
        add(
            "HIL-07",
            "device_policy",
            "The app cannot be uninstalled by the child",
            FAIL,
            "the policy dump shows uninstall is not blocked",
        )
    else:
        add(
            "HIL-07",
            "device_policy",
            "The app cannot be uninstalled by the child",
            UNKNOWN,
            "the policy dump did not print the uninstall block; check with `adb shell dpm`",
        )

    # HIL-08 Private DNS. Strict mode with a host is what makes a blocking DNS policy real;
    # opportunistic mode is a promise the network may ignore.
    mode = connectivity.get("private_dns_mode", "").strip()
    specifier = connectivity.get("private_dns_specifier", "").strip()
    if not mode:
        add("HIL-08", "connectivity", "Private DNS is strict", UNKNOWN, "private_dns_mode was not readable")
    elif mode == "hostname" and specifier and (not options.expect_private_dns or specifier == options.expect_private_dns):
        add("HIL-08", "connectivity", "Private DNS is strict", PASS, f"hostname {specifier}")
    elif options.expect_private_dns and mode != "hostname":
        add(
            "HIL-08",
            "connectivity",
            "Private DNS is strict",
            FAIL,
            f"mode is {mode or 'unreadable'} with specifier {specifier or '(none)'}; expected hostname "
            f"{options.expect_private_dns}",
        )
    elif options.expect_private_dns:
        add(
            "HIL-08",
            "connectivity",
            "Private DNS is strict",
            FAIL,
            f"specifier is {specifier or '(none)'}, expected {options.expect_private_dns}",
        )
    elif mode == "hostname":
        add("HIL-08", "connectivity", "Private DNS is strict", WARN, "hostname mode with no specifier")
    else:
        add(
            "HIL-08",
            "connectivity",
            "Private DNS is strict",
            WARN,
            f"mode is {mode}; no policy asked for a strict hostname on this run",
        )

    # HIL-09 the OEM matrix. A package this phone needs to place a call, type, or install
    # anything must still be installed, visible and enabled. Absence is not a violation — a
    # Pixel has no Samsung dialer — but present-and-switched-off is, and so is a protected
    # package the dump says nothing about.
    profile = catalogue.profile(identity.manufacturer, identity.brand) if catalogue else None
    matrix_rows: list[dict[str, object]] = []
    if not packages:
        add("HIL-09", "packages", "The OEM's own packages are intact", UNKNOWN, "no package dump to read")
    elif not identity.readable:
        add("HIL-09", "packages", "The OEM's own packages are intact", UNKNOWN, "no identity to choose a profile")
    elif profile is None:
        add(
            "HIL-09",
            "packages",
            "The OEM's own packages are intact",
            WARN,
            f"{identity.manufacturer or identity.brand} is not in {oem_matrix.ASSET_NAME}; the phone showed the "
            "generic battery steps and no baseline was checked",
        )
    else:
        broken: list[str] = []
        unread: list[str] = []
        covered: set[str] = set()
        for name in profile.protected_packages:
            covered.add(name)
            state = packages.get(name)
            if state is None:
                matrix_rows.append({"package": name, "present": False, "state": "absent", "verdict": "n/a"})
                continue
            usable = state.usable
            if usable is None:
                unread.append(name)
                matrix_rows.append({"package": name, "present": True, "state": "unreadable", "verdict": UNKNOWN})
            elif usable:
                matrix_rows.append({"package": name, "present": True, "state": "usable", "verdict": PASS})
            else:
                broken.append(name)
                state_word = (
                    "suspended"
                    if state.suspended
                    else "hidden"
                    if state.hidden
                    else "uninstalled for the user"
                    if state.installed is False
                    else _DISABLED_STATES.get(state.enabled_state, "disabled")
                )
                matrix_rows.append({"package": name, "present": True, "state": state_word, "verdict": FAIL})
        # Quirks that name a package are the same assertion, one level down.
        for quirk in profile.quirks:
            if quirk.kind != "package_state" or not quirk.package:
                continue
            if quirk.package in covered:
                # The baseline already asserts this package; a second row would inflate the
                # count and read as a second, independent fact. The quirk table still shows
                # it as asserted.
                continue
            state = packages.get(quirk.package)
            if state is None:
                matrix_rows.append(
                    {"package": quirk.package, "present": False, "state": "absent", "verdict": "n/a", "quirk": quirk.id}
                )
                continue
            usable = state.usable
            verdict = UNKNOWN if usable is None else PASS if usable else FAIL
            matrix_rows.append(
                {
                    "package": quirk.package,
                    "present": True,
                    "state": "usable" if usable else "not usable",
                    "verdict": verdict,
                    "quirk": quirk.id,
                }
            )
            if usable is False:
                broken.append(f"{quirk.package} ({quirk.id})")
            elif usable is None:
                unread.append(quirk.package)
        if broken:
            add(
                "HIL-09",
                "packages",
                "The OEM's own packages are intact",
                FAIL,
                f"{profile.label}: {', '.join(broken)} must stay installed and enabled on this image",
            )
        elif unread:
            add(
                "HIL-09",
                "packages",
                "The OEM's own packages are intact",
                UNKNOWN,
                f"the dump gave no state for {', '.join(unread)}",
            )
        else:
            checked = len([row for row in matrix_rows if row["verdict"] == PASS])
            add(
                "HIL-09",
                "packages",
                "The OEM's own packages are intact",
                PASS,
                f"{checked} of {profile.label}'s baseline packages present and usable"
                if checked
                else f"none of {profile.label}'s baseline packages are on this image (not a failure)",
            )

    # HIL-10/11 the two AppOps the guard needs. ACCESS_RESTRICTED_SETTINGS was added in
    # Android 13: without it a sideloaded install cannot reach the accessibility toggle at
    # all, which is the W08-01A guide's whole subject.
    usage = appops.get("usage_stats", "").strip()
    restricted = appops.get("restricted_settings", "").strip()
    if not usage:
        add("HIL-11", "appops", "Usage access is granted", UNKNOWN, "GET_USAGE_STATS was not readable")
    elif usage in ("allow", "foreground"):
        add("HIL-11", "appops", "Usage access is granted", PASS, f"GET_USAGE_STATS: {usage}")
    else:
        add(
            "HIL-11",
            "appops",
            "Usage access is granted",
            FAIL,
            f"GET_USAGE_STATS: {usage}; the guard cannot measure usage and nothing is enforced",
        )
    needs_restricted = (identity.sdk or 0) >= 33
    if identity.sdk is None:
        add(
            "HIL-10",
            "appops",
            "Restricted settings are allowed",
            UNKNOWN,
            "the API level was not readable, so it is unknown whether this phone gates restricted settings",
        )
    elif not needs_restricted:
        add(
            "HIL-10",
            "appops",
            "Restricted settings are allowed",
            SKIP,
            f"API {identity.sdk} predates the restricted-settings gate",
        )
    elif not restricted:
        add("HIL-10", "appops", "Restricted settings are allowed", UNKNOWN, "ACCESS_RESTRICTED_SETTINGS was not readable")
    elif restricted in ("allow", "foreground", "default"):
        verdict = PASS if restricted == "allow" else WARN
        add(
            "HIL-10",
            "appops",
            "Restricted settings are allowed",
            verdict,
            f"ACCESS_RESTRICTED_SETTINGS: {restricted}"
            + ("" if verdict == PASS else " — the child still has to allow it from App info"),
        )
    else:
        add(
            "HIL-10",
            "appops",
            "Restricted settings are allowed",
            FAIL,
            f"ACCESS_RESTRICTED_SETTINGS: {restricted}; the accessibility toggle stays greyed out (v7 W08-01A)",
        )

    # HIL-12 the notification listener. v0.5.5 invariant: the setting is parsed directly
    # rather than through NotificationManagerListener, so the bench reads the setting too.
    if PACKAGE in listeners:
        add("HIL-12", "listeners", "The notification listener is bound", PASS, f"{PACKAGE} is in enabled_notification_listeners")
    elif not sections["listeners"].strip():
        add("HIL-12", "listeners", "The notification listener is bound", UNKNOWN, "the setting was not readable")
    else:
        add(
            "HIL-12",
            "listeners",
            "The notification listener is bound",
            WARN,
            "not bound; the diary loses notification records until the child re-grants it",
        )

    # HIL-13 the battery exemption. Guidance, not enforcement: the app cannot grant it, so a
    # missing exemption is a WARN with the sentence a parent can act on.
    hits = job.get("whitelist_hits", "").strip()
    bucket = job.get("standby_bucket", "").strip()
    bucket_name = STANDBY_BUCKETS.get(int(bucket), bucket) if bucket.lstrip("-").isdigit() else (bucket or "unreadable")
    if hits.isdigit() and int(hits) > 0:
        add("HIL-13", "jobscheduler", "The battery exemption is in place", PASS, f"doze whitelist, bucket {bucket_name}")
    elif hits.isdigit():
        add(
            "HIL-13",
            "jobscheduler",
            "The battery exemption is in place",
            WARN,
            f"not exempt (bucket {bucket_name}); an OEM battery manager may stop the overnight sync",
        )
    else:
        add("HIL-13", "jobscheduler", "The battery exemption is in place", UNKNOWN, "the doze whitelist was not readable")

    # HIL-14 the card's headline number. The read is measured, not asserted.
    if options.read_ms is None:
        add("HIL-14", "budget", "The read fits the 10-second budget", UNKNOWN, "no elapsed time was passed in")
    elif options.read_ms > options.budget_ms:
        add(
            "HIL-14",
            "budget",
            "The read fits the 10-second budget",
            FAIL,
            f"{options.read_ms} ms against a {options.budget_ms} ms budget; a second round trip or a slow "
            "`dumpsys` is the usual cause",
        )
    else:
        add(
            "HIL-14",
            "budget",
            "The read fits the 10-second budget",
            PASS,
            f"{options.read_ms} ms of {options.budget_ms} ms",
        )

    # HIL-15 the catalogue knows this vendor. A phone the shipped data has never heard of
    # still works (the generic steps are correct), so this is a WARN that names the gap.
    if not identity.readable:
        add("HIL-15", "identity", "The shipped catalogue knows this vendor", UNKNOWN, "no identity to match")
    elif profile is None:
        add(
            "HIL-15",
            "identity",
            "The shipped catalogue knows this vendor",
            WARN,
            f"no entry for {identity.manufacturer or identity.brand}; the bench diffed nothing for this image",
        )
    else:
        add(
            "HIL-15",
            "identity",
            "The shipped catalogue knows this vendor",
            PASS,
            f"{profile.label}: {len(profile.protected_packages)} protected package(s), "
            f"{len(profile.quirks)} quirk(s)",
        )

    facts: dict[str, object] = {
        "meta": {
            "serial": meta.get("serial", ""),
            "read_ms": options.read_ms,
            "captured_at": meta.get("captured_at", ""),
        },
        "identity": {
            "manufacturer": identity.manufacturer,
            "brand": identity.brand,
            "model": identity.model,
            "sdk": identity.sdk,
            "release": identity.release,
            "fingerprint": identity.fingerprint,
            "build_type": identity.build_type,
            "build_tags": identity.build_tags,
            "version_name": identity.version_name,
            "version_code": identity.version_code,
            "target_sdk": identity.target_sdk,
            "flags": sorted(identity.flags),
        },
        "tier": tier,
        "policy": {
            "owner": policy.owner_package,
            "owner_flags": sorted(policy.owner_flags),
            "affiliation_ids": sorted(policy.affiliation_ids),
            "restrictions": sorted(policy.restrictions),
            "restrictions_readable": policy.restrictions_readable,
            "uninstall_blocked": policy.uninstall_blocked,
            "user_control_disabled": sorted(policy.user_control_packages),
            "active_admins": sorted(policy.active_admins),
        },
        "connectivity": connectivity,
        "appops": appops,
        "listeners": sorted(listeners),
        "jobscheduler": job,
        "packages": {
            "count": len(packages),
            "hidden": sorted(name for name, state in packages.items() if state.hidden),
            "suspended": sorted(name for name, state in packages.items() if state.suspended),
            "uninstalled_for_user": sorted(name for name, state in packages.items() if state.installed is False),
        },
        "oem": {
            "vendor": profile.key if profile else "",
            "label": profile.label if profile else "",
            "matrix": matrix_rows,
            "quirks": [
                {"id": quirk.id, "kind": quirk.kind, "note": quirk.note, "asserted": quirk.kind == "package_state"}
                for quirk in (profile.quirks if profile else [])
            ],
        },
    }
    return checks, facts


# --------------------------------------------------------------------------- reporting


def exit_code(checks: list[Check]) -> int:
    """1 if anything failed, else 3 if a required fact was unreadable, else 0.

    UNKNOWN outranks a clean run because "could not read this phone" is not "this phone is
    fine". WARN never fails a run: a bench is not the thing that grants a battery exemption.
    """
    if any(check.verdict == FAIL for check in checks):
        return 1
    if any(check.verdict == UNKNOWN for check in checks):
        return 3
    return 0


def summarise(checks: list[Check], read_ms: int | None, budget_ms: int) -> str:
    counts = {verdict: 0 for verdict in (PASS, FAIL, WARN, SKIP, UNKNOWN)}
    for check in checks:
        counts[check.verdict] += 1
    code = exit_code(checks)
    word = {0: "PASS", 1: "FAIL", 3: "NOT MEASURED"}[code]
    read = f", read {read_ms} ms" if read_ms is not None else ""
    return (
        f"HIL: {word} — {len(checks)} checks: {counts[PASS]} pass, {counts[FAIL]} fail, {counts[WARN]} warn, "
        f"{counts[SKIP]} skipped, {counts[UNKNOWN]} unknown{read}"
    )


def markdown(checks: list[Check], facts: dict[str, object], budget_ms: int, header: dict[str, str]) -> str:
    identity = facts["identity"]
    assert isinstance(identity, dict)
    oem = facts["oem"]
    assert isinstance(oem, dict)
    meta = facts["meta"]
    assert isinstance(meta, dict)
    serial = header.get("serial") or str(meta.get("serial") or "") or "not recorded"
    # The timing comes from the facts, not from the caller's Options: a replayed capture
    # carries its own, and `analyse` copies rather than mutating what it was given.
    observed = meta.get("read_ms")
    read_ms = observed if isinstance(observed, int) else None
    lines = [
        f"## HIL bench — {identity['model'] or 'unknown phone'} ({identity['manufacturer'] or 'unknown vendor'})",
        "",
        "| Field | Value |",
        "| :--- | :--- |",
        f"| Serial | {serial} |",
        f"| Android | {identity['release'] or '?'} (API {identity['sdk'] or '?'}), {identity['build_type'] or '?'} / "
        f"{identity['build_tags'] or '?'} |",
        f"| Phone Diary | {identity['version_name'] or '?'} ({identity['version_code'] or '?'}) |",
        f"| Fingerprint | `{identity['fingerprint'] or 'unreadable'}` |",
        f"| Tier | {facts['tier']} |",
        f"| Read | {read_ms if read_ms is not None else '?'} ms of {budget_ms} ms |",
        f"| Bench | tools/test-device-owner-hil.sh |",
        "",
        "| Check | Probe | Verdict | Detail |",
        "| :--- | :--- | :--- | :--- |",
    ]
    for check in checks:
        lines.append(f"| {check.id} | {check.probe} | {check.verdict} | {check.title} — {check.detail} |")
    matrix = oem.get("matrix") or []
    lines += ["", f"### OEM quirk matrix — {oem.get('label') or 'no profile'}", ""]
    if matrix:
        lines += ["| Package | On this phone | State | Verdict |", "| :--- | :--- | :--- | :--- |"]
        for row in matrix:
            assert isinstance(row, dict)
            name = row["package"] + (f" (`{row['quirk']}`)" if row.get("quirk") else "")
            lines.append(f"| {name} | {'yes' if row['present'] else 'no'} | {row['state']} | {row['verdict']} |")
    else:
        lines.append("_No baseline to diff: the shipped catalogue has no protected packages for this vendor._")
    quirks = oem.get("quirks") or []
    if quirks:
        lines += ["", "| Quirk | Kind | Asserted | Note |", "| :--- | :--- | :--- | :--- |"]
        for quirk in quirks:
            assert isinstance(quirk, dict)
            lines.append(
                f"| `{quirk['id']}` | {quirk['kind']} | {'yes' if quirk['asserted'] else 'no'} | {quirk['note']} |"
            )
    unknown = [check for check in checks if check.verdict == UNKNOWN]
    if unknown:
        lines += ["", "### Not measured", ""]
        lines += [f"- {check.id} {check.title}: {check.detail}" for check in unknown]
    skipped = [check for check in checks if check.verdict == SKIP]
    if skipped:
        lines += ["", "### Not applicable to this run", ""]
        lines += [f"- {check.id} {check.title}: {check.detail}" for check in skipped]
    lines += ["", "---", "", "```text", summarise(checks, read_ms, budget_ms), "```", ""]
    return "\n".join(lines)


# --------------------------------------------------------------------------- CLI


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Turn a HIL capture into verdicts. The shell script does the device I/O.",
        epilog="Exit 0 pass, 1 fail, 2 usage, 3 nothing failed but something could not be read.",
    )
    parser.add_argument("--capture", required=True, help="capture file written by the bench's seven probes")
    parser.add_argument("--tier", choices=("auto", "device-owner", "ordinary"), default="auto")
    parser.add_argument("--allow-debug", action="store_true", help="this is a debug build being cycled, not a release")
    parser.add_argument("--expect-restriction", action="append", default=[], metavar="NAME")
    parser.add_argument("--expect-private-dns", metavar="HOST")
    parser.add_argument("--expect-affiliation", metavar="ID")
    parser.add_argument("--expect-no-uninstall-block", action="store_true")
    parser.add_argument("--read-ms", type=int, default=None, help="elapsed time of the multiplexed read")
    parser.add_argument("--budget-ms", type=int, default=10_000)
    parser.add_argument("--catalogue", default=None, help="default: android/app/src/main/assets/oem-quirks.json")
    parser.add_argument("--json", metavar="PATH", help="also write the facts and verdicts as JSON")
    parser.add_argument("--markdown", metavar="PATH", help="also write the report as Markdown")
    parser.add_argument("--serial", default="", help="serial to print in the report header")
    args = parser.parse_args(argv)

    capture_path = Path(args.capture)
    if not capture_path.is_file():
        raise UsageError(f"no capture at {capture_path}")
    catalogue_path = Path(args.catalogue) if args.catalogue else oem_matrix.default_asset()
    catalogue = oem_matrix.load(catalogue_path)

    options = Options(
        tier=args.tier,
        allow_debug=args.allow_debug,
        expect_restriction=tuple(args.expect_restriction),
        expect_private_dns=args.expect_private_dns,
        expect_affiliation=args.expect_affiliation,
        expect_uninstall_block=not args.expect_no_uninstall_block,
        read_ms=args.read_ms,
        budget_ms=args.budget_ms,
    )
    checks, facts = analyse(capture_path.read_text(encoding="utf-8", errors="replace"), options, catalogue)
    report = markdown(checks, facts, options.budget_ms, {"serial": args.serial})
    print(report)

    if args.markdown:
        Path(args.markdown).write_text(report + "\n", encoding="utf-8")
    if args.json:
        payload = {
            "checks": [check.__dict__ for check in checks],
            "facts": facts,
            "options": {key: value for key, value in options.__dict__.items() if not key.startswith("_")},
            "exit": exit_code(checks),
        }
        Path(args.json).write_text(json.dumps(payload, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    return exit_code(checks)


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except UsageError as error:
        print(f"hil: {error}", file=sys.stderr)
        raise SystemExit(2) from None
