#!/usr/bin/env python3
"""Tests for the 10-second HIL bench: the parser, the catalogue gate, and the script itself.

The bench exists because a handset cannot be assumed, so its own gate cannot assume one
either. Three layers, in the order they fail:

1. **Parsers** — `dumpsys` output differs between releases and OEM images, so the shapes
   this build claims to understand are pinned one by one, including the shapes it must
   refuse to guess at.
2. **Fixtures** — `tools/fixtures/hil/<case>/capture.txt` replayed through the real shell
   script via `--from-capture`, with `expect.json` naming the verdict of every check and
   the exit code. Eight cases across API 31-36, four vendors, both tiers, and one phone that
   answered nothing.
3. **Negative controls** — each fixture is mutated in memory to break exactly one fact, and
   the test asserts the verdict flips. A gate that has never been seen to fail is a gate
   nobody should trust; that is the same rule `portal/test/nojs/` follows.

The script is also driven through a stub `adb` (`PD_HIL_ADB`) so the device I/O path —
serial resolution, the multiplexed read, the elapsed-time measurement — runs in CI without
a phone. `--budget-ms` is what proves the 10-second claim can fail.

Run: python3 tools/test_hil_bench.py
"""

from __future__ import annotations

import importlib.util
import json
import os
import stat
import subprocess
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
HIL_DIR = ROOT / "tools" / "hil"
FIXTURES = ROOT / "tools" / "fixtures" / "hil"
SCRIPT = ROOT / "tools" / "test-device-owner-hil.sh"
CATALOGUE = ROOT / "android" / "app" / "src" / "main" / "assets" / "oem-quirks.json"


def _load(name: str):
    spec = importlib.util.spec_from_file_location(name, HIL_DIR / f"{name}.py")
    assert spec and spec.loader
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    sys.path.insert(0, str(HIL_DIR))
    spec.loader.exec_module(module)
    return module


oem_matrix = _load("oem_matrix")
hil = _load("hil_probe")


# --------------------------------------------------------------------------- helpers

CLEAN = FIXTURES / "samsung-api34-device-owner" / "capture.txt"


def capture(name: str) -> str:
    return (FIXTURES / name / "capture.txt").read_text(encoding="utf-8")


def verdicts(checks) -> dict[str, str]:
    return {check.id: check.verdict for check in checks}


def analyse(text: str, **options):
    catalogue = oem_matrix.load(CATALOGUE)
    return hil.analyse(text, hil.Options(**options), catalogue)


def run_script(*args: str, env: dict[str, str] | None = None, timeout: int = 120):
    environment = dict(os.environ)
    environment.pop("ANDROID_SERIAL", None)
    environment.pop("PD_HIL_SERIAL", None)
    environment.pop("PD_HIL_ADB", None)
    if env:
        environment.update(env)
    completed = subprocess.run(
        ["bash", str(SCRIPT), *args],
        capture_output=True,
        text=True,
        cwd=ROOT,
        env=environment,
        timeout=timeout,
    )
    return completed.returncode, completed.stdout, completed.stderr


def stub_adb(directory: Path, *, devices: str = "stub-device\tdevice", sleep: float = 0.0, fail: bool = False) -> Path:
    """An `adb` that answers `devices` and, for `shell`, prints PD_STUB_CAPTURE."""
    path = directory / "adb"
    body = textwrap.dedent(
        f"""\
        #!/usr/bin/env bash
        # Stands in for adb: the bench must be exercisable without a phone.
        if [[ "$*" == *" devices"* || "$1" == "devices" ]]; then
          echo "List of devices attached"
          printf '%s\\n' "{devices}"
          exit 0
        fi
        sleep {sleep}
        if [[ "{'1' if fail else '0'}" == "1" ]]; then
          echo "error: device offline" >&2
          exit 1
        fi
        if [[ -n "${{PD_STUB_CAPTURE:-}}" ]]; then
          cat "$PD_STUB_CAPTURE"
        fi
        exit 0
        """
    )
    path.write_text(body, encoding="utf-8")
    path.chmod(path.stat().st_mode | stat.S_IEXEC)
    return path


# --------------------------------------------------------------------------- parsers


class SplitCaptureTest(unittest.TestCase):
    def test_every_probe_gets_a_section_even_when_absent(self) -> None:
        sections = hil.split_capture("@@ PD-HIL identity @@\nmanufacturer=Google\n")
        self.assertEqual(set(sections), set(hil.PROBES))
        self.assertEqual(sections["identity"], "manufacturer=Google")
        self.assertEqual(sections["packages"], "")

    def test_an_unknown_marker_is_ignored_rather_than_refused(self) -> None:
        sections = hil.split_capture("@@ PD-HIL something-new @@\nhello\n@@ PD-HIL identity @@\nmanufacturer=Google\n")
        self.assertEqual(sections["identity"], "manufacturer=Google")
        self.assertNotIn("hello", "".join(sections.values()))

    def test_a_marker_inside_device_output_does_not_start_a_section(self) -> None:
        # `@@ PD-HIL x @@` is only a marker at the start of a line; a quote of it in a dump
        # must not split a section and move a fact into the wrong probe.
        sections = hil.split_capture("@@ PD-HIL identity @@\nnote=see @@ PD-HIL packages @@\n")
        self.assertIn("see @@ PD-HIL packages @@", sections["identity"])


class ParseIdentityTest(unittest.TestCase):
    def test_identity_and_package_state(self) -> None:
        identity = hil.parse_identity(hil.split_capture(capture("samsung-api34-device-owner"))["identity"])
        self.assertEqual(identity.manufacturer, "samsung")
        self.assertEqual(identity.sdk, 34)
        self.assertEqual(identity.version_code, "2026120802")
        self.assertNotIn("DEBUGGABLE", identity.flags)
        self.assertTrue(identity.installed)
        self.assertFalse(identity.suspended)
        self.assertEqual(identity.enabled_state, 0)

    def test_a_dump_without_flags_is_not_read_as_clean(self) -> None:
        identity = hil.parse_identity("manufacturer=Google\nmodel=Pixel\nsdk=34\n")
        self.assertEqual(identity.flags, set())

    def test_missing_package_fields_are_none_not_false(self) -> None:
        identity = hil.parse_identity("manufacturer=Google\nmodel=Pixel\nsdk=34\nThe user 0 line is missing\n")
        self.assertIsNone(identity.installed)
        self.assertIsNone(identity.hidden)


class ParsePolicyTest(unittest.TestCase):
    def test_owner_flags_and_affiliation(self) -> None:
        facts = hil.parse_device_policy(
            hil.split_capture(capture("samsung-api34-device-owner"))["device_policy"]
        )
        self.assertEqual(facts.owner_package, "com.jeffers.phonediary")
        self.assertIn("DeviceOwner", facts.owner_flags)
        self.assertIn("Affiliated", facts.owner_flags)
        self.assertEqual(facts.affiliation_ids, {"phonediary-primary"})
        self.assertTrue(facts.restrictions_readable)
        self.assertTrue(facts.uninstall_blocked)
        self.assertIn("com.jeffers.phonediary", facts.user_control_packages)

    def test_no_owner_is_read_as_the_ordinary_tier(self) -> None:
        facts = hil.parse_device_policy(hil.split_capture(capture("pixel-api36-ordinary-install"))["device_policy"])
        self.assertFalse(facts.has_owner)
        self.assertEqual(facts.active_admins, set())

    def test_an_empty_dump_is_unreadable_not_empty(self) -> None:
        facts = hil.parse_device_policy("")
        self.assertFalse(facts.has_owner)
        self.assertFalse(facts.restrictions_readable)
        self.assertIsNone(facts.uninstall_blocked)

    def test_an_admin_printed_as_admin_info_is_still_found(self) -> None:
        # `dumpsys deviceadmin` prints AdminInfo{hash pkg/.Class}; missing that shape would
        # let an ordinary install with somebody else's admin read as clean.
        facts = hil.parse_device_policy(
            hil.split_capture(capture("pixel-api34-owner-removed-admin-left"))["device_policy"]
        )
        self.assertEqual(facts.active_admins, {"com.example.mdm"})


class ParsePackagesTest(unittest.TestCase):
    def test_states_per_package(self) -> None:
        packages = hil.parse_packages(hil.split_capture(capture("xiaomi-api33-suspended-securitycenter"))["packages"])
        self.assertTrue(packages["com.miui.securitycenter"].suspended)
        self.assertFalse(packages["com.miui.securitycenter"].usable)
        self.assertTrue(packages["com.miui.powerkeeper"].usable)

    def test_a_package_with_no_user_line_is_unreadable(self) -> None:
        packages = hil.parse_packages("Package [com.example.app] (abc):\n")
        self.assertIsNone(packages["com.example.app"].usable)

    def test_hidden_and_disabled_are_not_usable(self) -> None:
        text = (
            "Package [com.example.hidden] (abc):\n  User 0: installed=true hidden=true suspended=false enabled=0\n"
            "Package [com.example.off] (abd):\n  User 0: installed=true hidden=false suspended=false enabled=3\n"
        )
        packages = hil.parse_packages(text)
        self.assertFalse(packages["com.example.hidden"].usable)
        self.assertFalse(packages["com.example.off"].usable)


class ParseSmallProbesTest(unittest.TestCase):
    def test_appops_and_listeners(self) -> None:
        sections = hil.split_capture(capture("samsung-api34-device-owner"))
        self.assertEqual(hil.parse_appops(sections["appops"])["usage_stats"], "allow")
        self.assertIn("com.jeffers.phonediary", hil.parse_listeners(sections["listeners"]))

    def test_an_appops_line_in_its_native_shape_is_read(self) -> None:
        self.assertEqual(hil.parse_appops("GET_USAGE_STATS: deny; time=+1d")["get_usage_stats"], "deny")

    def test_a_null_listener_setting_binds_nothing(self) -> None:
        self.assertEqual(hil.parse_listeners("enabled=null"), {"null"})

    def test_connectivity_and_jobscheduler(self) -> None:
        sections = hil.split_capture(capture("samsung-api34-device-owner"))
        self.assertEqual(hil.parse_connectivity(sections["connectivity"])["private_dns_mode"], "hostname")
        self.assertEqual(hil.parse_jobscheduler(sections["jobscheduler"])["whitelist_hits"], "1")


# --------------------------------------------------------------------------- verdicts


class VerdictTest(unittest.TestCase):
    def test_a_clean_capture_passes_every_check(self) -> None:
        checks, _ = analyse(capture("samsung-api34-device-owner"))
        self.assertEqual({check.verdict for check in checks}, {hil.PASS})
        self.assertEqual(len(checks), 15)
        self.assertEqual(hil.exit_code(checks), 0)

    def test_failures_outrank_unknowns(self) -> None:
        checks = [hil.Check("HIL-01", "identity", "t", hil.UNKNOWN, "d"), hil.Check("HIL-02", "identity", "t", hil.FAIL, "d")]
        self.assertEqual(hil.exit_code(checks), 1)

    def test_warnings_do_not_fail_a_run(self) -> None:
        checks = [hil.Check("HIL-01", "identity", "t", hil.WARN, "d")]
        self.assertEqual(hil.exit_code(checks), 0)

    def test_an_unreadable_capture_is_exit_three(self) -> None:
        checks, _ = analyse(capture("aosp-api33-unreadable"))
        self.assertEqual(hil.exit_code(checks), 3)
        self.assertEqual(verdicts(checks)["HIL-04"], hil.UNKNOWN)

    def test_the_tier_is_never_guessed(self) -> None:
        # No owner and no "no owner" line: the bench must not call it ordinary, because that
        # would skip the four Device Owner checks.
        checks, facts = analyse("@@ PD-HIL identity @@\nmanufacturer=Google\nmodel=Pixel\nsdk=34\n")
        self.assertEqual(facts["tier"], "unknown")
        for check_id in ("HIL-04", "HIL-05", "HIL-06", "HIL-07"):
            self.assertEqual(verdicts(checks)[check_id], hil.UNKNOWN, check_id)

    def test_a_requested_tier_is_honoured(self) -> None:
        checks, facts = analyse(capture("pixel-api36-ordinary-install"), tier="ordinary")
        self.assertEqual(facts["tier"], "ordinary")
        checks, facts = analyse(capture("samsung-api34-device-owner"), tier="device-owner")
        self.assertEqual(facts["tier"], "device-owner")

    def test_an_expected_private_dns_host_is_enforced(self) -> None:
        checks, _ = analyse(capture("pixel-api36-ordinary-install"), expect_private_dns="family-filter.dns.example")
        self.assertEqual(verdicts(checks)["HIL-08"], hil.FAIL)

    def test_an_expected_restriction_is_enforced(self) -> None:
        checks, _ = analyse(capture("samsung-api34-device-owner"), expect_restriction="no_bluetooth")
        self.assertEqual(verdicts(checks)["HIL-06"], hil.FAIL)

    def test_an_expected_affiliation_is_enforced(self) -> None:
        checks, _ = analyse(capture("samsung-api34-device-owner"), expect_affiliation="another-family")
        self.assertEqual(verdicts(checks)["HIL-05"], hil.UNKNOWN)

    def test_the_budget_can_fail(self) -> None:
        checks, _ = analyse(capture("samsung-api34-device-owner"), read_ms=12_000)
        self.assertEqual(verdicts(checks)["HIL-14"], hil.FAIL)

    def test_a_missing_measurement_is_unknown_not_fast(self) -> None:
        text = capture("samsung-api34-device-owner").replace("read_ms=812\n", "")
        checks, _ = analyse(text)
        self.assertEqual(verdicts(checks)["HIL-14"], hil.UNKNOWN)


class NegativeControlTest(unittest.TestCase):
    """Break exactly one fact at a time; the corresponding verdict must flip."""

    def mutate(self, old: str, new: str, **options):
        text = capture("samsung-api34-device-owner").replace(old, new)
        self.assertNotEqual(text, capture("samsung-api34-device-owner"), f"the mutation {old!r} matched nothing")
        return analyse(text, **options)

    def test_a_suspended_dialer_fails_the_matrix(self) -> None:
        checks, _ = self.mutate(
            "Package [com.samsung.android.dialer] (2050ca):\n"
            "  User 0: ceDataInode=0 installed=true hidden=false suspended=false",
            "Package [com.samsung.android.dialer] (2050ca):\n"
            "  User 0: ceDataInode=0 installed=true hidden=false suspended=true",
        )
        self.assertEqual(verdicts(checks)["HIL-09"], hil.FAIL)

    def test_a_missing_core_restriction_fails(self) -> None:
        checks, _ = self.mutate("    no_config_date_time\n", "")
        self.assertEqual(verdicts(checks)["HIL-06"], hil.FAIL)

    def test_a_denied_usage_op_fails(self) -> None:
        checks, _ = self.mutate("usage_stats=allow", "usage_stats=deny")
        self.assertEqual(verdicts(checks)["HIL-11"], hil.FAIL)

    def test_a_denied_restricted_settings_op_fails(self) -> None:
        checks, _ = self.mutate("restricted_settings=allow", "restricted_settings=deny")
        self.assertEqual(verdicts(checks)["HIL-10"], hil.FAIL)

    def test_a_missing_listener_warns(self) -> None:
        checks, _ = self.mutate(
            "enabled=com.jeffers.phonediary/com.jeffers.phonediary.guard.NotificationLoggerService:2.0",
            "enabled=null",
        )
        self.assertEqual(verdicts(checks)["HIL-12"], hil.WARN)

    def test_no_battery_exemption_warns_with_a_sentence(self) -> None:
        checks, _ = self.mutate("whitelist_hits=1", "whitelist_hits=0")
        self.assertEqual(verdicts(checks)["HIL-13"], hil.WARN)

    def test_an_owner_that_is_not_this_app_fails(self) -> None:
        text = capture("samsung-api34-device-owner").replace(
            "User 0: admin=ComponentInfo{com.jeffers.phonediary/com.jeffers.phonediary.admin.PhoneDiaryAdmin},"
            "DeviceOwner,Affiliated",
            "User 0: admin=ComponentInfo{com.example.mdm/com.example.mdm.Admin},DeviceOwner,Affiliated",
        )
        checks, _ = analyse(text)
        self.assertEqual(verdicts(checks)["HIL-04"], hil.FAIL)

    def test_a_package_dump_that_says_nothing_is_unknown(self) -> None:
        text = capture("samsung-api34-device-owner")
        start = text.index("@@ PD-HIL packages @@")
        end = text.index("@@ PD-HIL appops @@")
        checks, _ = analyse(text[:start] + "@@ PD-HIL packages @@\n" + text[end:])
        self.assertEqual(verdicts(checks)["HIL-09"], hil.UNKNOWN)

    def test_an_unlisted_vendor_warns_and_names_the_gap(self) -> None:
        text = capture("samsung-api34-device-owner").replace("manufacturer=samsung\nbrand=samsung", "manufacturer=Fairphone\nbrand=Fairphone")
        checks, _ = analyse(text)
        self.assertEqual(verdicts(checks)["HIL-15"], hil.WARN)
        self.assertEqual(verdicts(checks)["HIL-09"], hil.WARN)

    def test_a_debuggable_build_fails_unless_declared(self) -> None:
        text = capture("samsung-api34-device-owner").replace("package_flags=[ HAS_CODE", "package_flags=[ DEBUGGABLE HAS_CODE")
        self.assertEqual(verdicts(analyse(text)[0])["HIL-03"], hil.FAIL)
        self.assertEqual(verdicts(analyse(text, allow_debug=True)[0])["HIL-03"], hil.SKIP)


# --------------------------------------------------------------------------- catalogue


class CatalogueTest(unittest.TestCase):
    def setUp(self) -> None:
        self.shipped = json.loads(CATALOGUE.read_text(encoding="utf-8"))

    def problems(self, mutate) -> list[str]:
        payload = json.loads(json.dumps(self.shipped))
        mutate(payload)
        try:
            oem_matrix.parse(json.dumps(payload))
        except oem_matrix.CatalogueError as error:
            return str(error).split("; ")
        return []

    def test_the_shipped_catalogue_is_valid(self) -> None:
        oem_matrix.load(CATALOGUE)

    def test_the_bench_vendors_all_carry_a_baseline(self) -> None:
        catalogue = oem_matrix.load(CATALOGUE)
        for vendor in oem_matrix.REQUIRED_VENDORS:
            profile = catalogue.manufacturers[vendor]
            self.assertTrue(profile.protected_packages, vendor)
            self.assertIsNotNone(profile.battery_settings, vendor)
            self.assertTrue(profile.quirks, vendor)

    def test_a_vendor_key_that_can_never_match_is_refused(self) -> None:
        problems = self.problems(lambda payload: payload["manufacturers"].update({"Samsung ": {"label": "S", "steps": ["x"]}}))
        self.assertTrue(any("can never be found" in problem for problem in problems), problems)

    def test_a_blank_step_is_refused(self) -> None:
        problems = self.problems(lambda payload: payload["manufacturers"]["google"].__setitem__("steps", ["  "]))
        self.assertTrue(any("a step is blank" in problem for problem in problems), problems)

    def test_a_duplicate_quirk_id_is_refused(self) -> None:
        def duplicate(payload):
            payload["manufacturers"]["motorola"]["quirks"][0]["id"] = "samsung.keyboard"

        problems = self.problems(duplicate)
        self.assertTrue(any("already used by samsung" in problem for problem in problems), problems)

    def test_a_package_state_quirk_without_a_package_is_refused(self) -> None:
        def drop(payload):
            payload["manufacturers"]["xiaomi"]["quirks"][0].pop("package")

        problems = self.problems(drop)
        self.assertTrue(any("names no package" in problem for problem in problems), problems)

    def test_an_unknown_quirk_kind_is_refused(self) -> None:
        def retype(payload):
            payload["manufacturers"]["google"]["quirks"][0]["kind"] = "vibes"

        problems = self.problems(retype)
        self.assertTrue(any("has kind 'vibes'" in problem for problem in problems), problems)

    def test_a_later_schema_is_refused_rather_than_half_read(self) -> None:
        problems = self.problems(lambda payload: payload.__setitem__("schema", 2))
        self.assertTrue(any("refuses a later one" in problem for problem in problems), problems)

    def test_a_missing_bench_vendor_is_refused(self) -> None:
        problems = self.problems(lambda payload: payload["manufacturers"].pop("xiaomi"))
        self.assertTrue(any("requires this vendor" in problem for problem in problems), problems)

    def test_a_vendor_with_nothing_to_diff_is_refused(self) -> None:
        problems = self.problems(lambda payload: payload["manufacturers"]["motorola"].__setitem__("protected_packages", []))
        self.assertTrue(any("would diff nothing" in problem for problem in problems), problems)

    def test_the_kotlin_matcher_and_this_one_agree(self) -> None:
        # `OemQuirks.batteryFor` takes the first word, lowercased, then the brand. The bench
        # must pick the same profile for the same inputs or the two disagree about a phone.
        catalogue = oem_matrix.load(CATALOGUE)
        self.assertEqual(catalogue.profile("Samsung Electronics").key, "samsung")
        self.assertEqual(catalogue.profile("unknown", "Xiaomi").key, "xiaomi")
        self.assertIsNone(catalogue.profile("Fairphone"))
        self.assertIsNone(catalogue.profile(""))

    def test_the_cli_reports_a_broken_catalogue_and_exits_non_zero(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            broken = Path(directory) / "oem-quirks.json"
            payload = json.loads(json.dumps(self.shipped))
            payload["manufacturers"]["samsung"]["steps"] = []
            broken.write_text(json.dumps(payload), encoding="utf-8")
            completed = subprocess.run(
                [sys.executable, str(HIL_DIR / "oem_matrix.py"), "--check", "--asset", str(broken)],
                capture_output=True,
                text=True,
                cwd=ROOT,
            )
            self.assertNotEqual(completed.returncode, 0)
            self.assertIn("FAIL", completed.stderr)


# --------------------------------------------------------------------------- the script


class FixtureReplayTest(unittest.TestCase):
    """Every fixture, replayed through the real script."""

    def test_every_fixture_has_an_expectation(self) -> None:
        directories = sorted(path for path in FIXTURES.iterdir() if path.is_dir())
        self.assertGreaterEqual(len(directories), 8)
        for directory in directories:
            self.assertTrue((directory / "capture.txt").is_file(), directory)
            self.assertTrue((directory / "expect.json").is_file(), directory)

    def test_every_fixture_replays_as_expected(self) -> None:
        for directory in sorted(path for path in FIXTURES.iterdir() if path.is_dir()):
            expectation = json.loads((directory / "expect.json").read_text(encoding="utf-8"))
            for run in expectation["runs"]:
                with self.subTest(fixture=directory.name, args=run["args"]):
                    code, out, err = run_script(
                        "--from-capture", str(directory / "capture.txt"), *run["args"]
                    )
                    self.assertEqual(code, run["exit"], f"{directory.name}: {err}")
                    observed = _verdicts_from_report(out)
                    for check_id, verdict in run["verdicts"].items():
                        self.assertEqual(observed.get(check_id), verdict, f"{directory.name} {check_id}")
                    for needle in run.get("contains", []):
                        self.assertIn(needle, out, directory.name)
                    for needle in run.get("absent", []):
                        self.assertNotIn(needle, out, directory.name)


def _verdicts_from_report(report: str) -> dict[str, str]:
    """Read the table the script prints, so the test also pins the report's shape."""
    found: dict[str, str] = {}
    for line in report.splitlines():
        if not line.startswith("| HIL-"):
            continue
        cells = [cell.strip() for cell in line.strip("|").split("|")]
        if len(cells) >= 3:
            found[cells[0]] = cells[2]
    return found


class ScriptTest(unittest.TestCase):
    def test_no_device_is_a_usage_error_with_an_instruction(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            adb = stub_adb(Path(directory), devices="")
            code, out, err = run_script(env={"PD_HIL_ADB": str(adb)})
            self.assertEqual(code, 2, out + err)
            self.assertIn("no device attached", err)

    def test_two_devices_without_a_serial_is_refused(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            adb = stub_adb(Path(directory), devices="first-device\tdevice\nsecond-device\tdevice")
            code, _out, err = run_script(env={"PD_HIL_ADB": str(adb)})
            self.assertEqual(code, 2)
            self.assertIn("pass --serial", err)

    def test_a_stubbed_read_produces_a_report(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            adb = stub_adb(Path(directory))
            code, out, err = run_script(
                "--serial", "stub-device",
                env={"PD_HIL_ADB": str(adb), "PD_STUB_CAPTURE": str(CLEAN)},
            )
            self.assertEqual(code, 0, out + err)
            self.assertIn("HIL bench — SM-F741U", out)
            self.assertIn("HIL: PASS", out)
            # The read is measured, and a stub is fast: the budget check must have a number.
            self.assertRegex(out, r"HIL-14 \| budget \| PASS \| [^|]+ — \d+ ms of 10000 ms")

    def test_the_single_device_is_picked_when_only_one_is_attached(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            adb = stub_adb(Path(directory))
            code, out, err = run_script(env={"PD_HIL_ADB": str(adb), "PD_STUB_CAPTURE": str(CLEAN)})
            self.assertEqual(code, 0, out + err)
            self.assertIn("| Serial | stub-device |", out)

    def test_the_ten_second_budget_can_fail(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            adb = stub_adb(Path(directory), sleep=0.6)
            code, out, _err = run_script(
                "--serial", "stub-device", "--budget-ms", "100",
                env={"PD_HIL_ADB": str(adb), "PD_STUB_CAPTURE": str(CLEAN)},
            )
            self.assertEqual(code, 1, out)
            self.assertIn("against a 100 ms budget", out)

    def test_a_failing_adb_still_reports_rather_than_lying(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            adb = stub_adb(Path(directory), fail=True)
            code, out, err = run_script("--serial", "stub-device", env={"PD_HIL_ADB": str(adb)})
            self.assertIn("adb shell reported an error", err)
            self.assertIn("NOT MEASURED", out)
            self.assertEqual(code, 3, out + err)

    def test_a_capture_directory_keeps_the_evidence(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            adb = stub_adb(Path(directory))
            keep = Path(directory) / "kept"
            code, out, err = run_script(
                "--serial", "stub-device", "--capture", str(keep),
                env={"PD_HIL_ADB": str(adb), "PD_STUB_CAPTURE": str(CLEAN)},
            )
            self.assertEqual(code, 0, out + err)
            for name in ("capture.txt", "report.md", "facts.json"):
                self.assertTrue((keep / name).is_file(), name)
            facts = json.loads((keep / "facts.json").read_text(encoding="utf-8"))
            self.assertEqual(facts["exit"], 0)
            self.assertEqual(facts["facts"]["oem"]["vendor"], "samsung")
            self.assertEqual(facts["facts"]["policy"]["owner"], "com.jeffers.phonediary")
            # The saved capture carries its own timing, so a replay is measured, not unknown.
            self.assertIn("read_ms=", (keep / "capture.txt").read_text(encoding="utf-8"))

    def test_a_replayed_capture_keeps_its_original_timing(self) -> None:
        code, out, err = run_script("--from-capture", str(CLEAN))
        self.assertEqual(code, 0, out + err)
        self.assertIn("| Read | 812 ms of 10000 ms |", out)

    def test_help_documents_the_exit_codes(self) -> None:
        code, out, _err = run_script("--help")
        self.assertEqual(code, 0)
        self.assertIn("3 nothing failed but something could not be read", out)

    def test_an_unknown_argument_is_a_usage_error(self) -> None:
        code, _out, err = run_script("--nonsense")
        self.assertEqual(code, 2)
        self.assertIn("unknown argument", err)


class ProbeScriptTest(unittest.TestCase):
    """The device-side script is the shell's only untested surface; stub Android and run it.

    A typo in one `sed` expression or a marker spelled differently would leave the parser
    reading an empty section, and nothing on this host would notice until a handset was
    attached. These stubs answer the way a Samsung phone does for one clean capture, so the
    whole path — heredoc, quoting, `getprop`, `dumpsys`, `appops`, `settings`, `am` — is
    exercised here.
    """

    STUBS = {
        "getprop": """\
            #!/bin/sh
            case "$1" in
              ro.product.manufacturer) echo samsung ;;
              ro.product.brand) echo samsung ;;
              ro.product.model) echo SM-F741U ;;
              ro.product.device) echo b6q ;;
              ro.build.version.sdk) echo 34 ;;
              ro.build.version.release) echo 14 ;;
              ro.build.fingerprint) echo samsung/b6q/b6q:14/UP1A:user/release-keys ;;
              ro.build.type) echo user ;;
              ro.build.tags) echo release-keys ;;
              *) echo "" ;;
            esac
            """,
        "dumpsys": """\
            #!/bin/sh
            case "$1" in
              package)
                if [ -n "$2" ]; then
                  cat <<'PKG'
            Packages:
              Package [com.jeffers.phonediary] (f3a1c0bd):
                versionCode=2026120802 minSdk=31 targetSdk=36
                versionName=0.27.0
                flags=[ HAS_CODE ALLOW_CLEAR_USER_DATA ]
                User 0: ceDataInode=1 installed=true hidden=false suspended=false stopped=false enabled=0
            PKG
                else
                  cat <<'ALL'
            Package [com.samsung.android.dialer] (2050ca):
              User 0: ceDataInode=0 installed=true hidden=false suspended=false stopped=false enabled=0
            Package [com.samsung.android.incallui] (cb97b5):
              User 0: ceDataInode=0 installed=true hidden=false suspended=false stopped=false enabled=0
            Package [com.samsung.android.honeyboard] (b988ae):
              User 0: ceDataInode=0 installed=true hidden=false suspended=false stopped=false enabled=0
            ALL
                fi
                ;;
              device_policy)
                cat <<'POLICY'
              Device Owner:
                admin=ComponentInfo{com.jeffers.phonediary/com.jeffers.phonediary.admin.PhoneDiaryAdmin}
                package=com.jeffers.phonediary
              mUserControlDisabledPackages=[com.jeffers.phonediary]
              Uninstall blocked: [com.jeffers.phonediary]
                no_config_date_time
                no_safe_boot
            POLICY
                ;;
              deviceadmin) echo "  AdminInfo{f3a1c0bd com.jeffers.phonediary/.admin.PhoneDiaryAdmin userId=0}" ;;
              deviceidle) echo "user,com.jeffers.phonediary,10023" ;;
              *) ;;
            esac
            """,
        "dpm": """\
            #!/bin/sh
            echo "User 0: admin=ComponentInfo{com.jeffers.phonediary/com.jeffers.phonediary.admin.PhoneDiaryAdmin},DeviceOwner,Affiliated"
            """,
        "settings": """\
            #!/bin/sh
            case "$3" in
              private_dns_mode) echo hostname ;;
              private_dns_specifier) echo family-filter.dns.example ;;
              enabled_notification_listeners) echo "com.jeffers.phonediary/com.jeffers.phonediary.guard.NotificationLoggerService:2.0" ;;
              *) echo null ;;
            esac
            """,
        "appops": """\
            #!/bin/sh
            case "$3" in
              GET_USAGE_STATS) echo "GET_USAGE_STATS: allow; time=+1d2h3m ago" ;;
              ACCESS_RESTRICTED_SETTINGS) echo "ACCESS_RESTRICTED_SETTINGS: allow;" ;;
              *) echo "No operations." ;;
            esac
            """,
        "am": """\
            #!/bin/sh
            echo 10
            """,
    }

    def test_the_device_script_produces_a_capture_the_parser_can_read(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            stubs = Path(directory)
            for name, body in self.STUBS.items():
                path = stubs / name
                path.write_text(textwrap.dedent(body), encoding="utf-8")
                path.chmod(path.stat().st_mode | stat.S_IEXEC)
            code, script, err = run_script("--print-probe-script")
            self.assertEqual(code, 0, err)
            self.assertIn("@@ PD-HIL identity @@", script)
            completed = subprocess.run(
                ["sh", "-c", script],
                capture_output=True,
                text=True,
                env={**os.environ, "PATH": f"{stubs}:{os.environ['PATH']}"},
                timeout=60,
            )
            self.assertEqual(completed.returncode, 0, completed.stderr)
            sections = hil.split_capture(completed.stdout)
            # `meta` is the shell's own bookkeeping and is prepended after the read, so the
            # device script is expected to print the seven probes and nothing else.
            self.assertNotIn("@@ PD-HIL meta @@", completed.stdout)
            for probe in (name for name in hil.PROBES if name != "meta"):
                self.assertIn(f"@@ PD-HIL {probe} @@", completed.stdout, probe)
            identity = hil.parse_identity(sections["identity"])
            self.assertEqual(identity.manufacturer, "samsung")
            self.assertEqual(identity.version_name, "0.27.0")
            self.assertEqual(identity.enabled_state, 0)
            facts = hil.parse_device_policy(sections["device_policy"])
            self.assertEqual(facts.owner_package, "com.jeffers.phonediary")
            self.assertIn("Affiliated", facts.owner_flags)
            self.assertIn("no_config_date_time", facts.restrictions)
            self.assertTrue(hil.parse_packages(sections["packages"]))
            self.assertEqual(hil.parse_appops(sections["appops"])["usage_stats"], "allow")
            self.assertEqual(hil.parse_connectivity(sections["connectivity"])["private_dns_mode"], "hostname")
            self.assertEqual(hil.parse_jobscheduler(sections["jobscheduler"])["whitelist_hits"], "1")
            checks, _ = analyse(completed.stdout, read_ms=120)
            self.assertEqual(hil.exit_code(checks), 0, [f"{c.id}={c.verdict}:{c.detail}" for c in checks])


if __name__ == "__main__":
    unittest.main(verbosity=2)
