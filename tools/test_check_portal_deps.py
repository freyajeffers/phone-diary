#!/usr/bin/env python3
"""Negative controls for `tools/check-portal-deps.py` (R12-SC-02).

The pin this checks is the browser build every visual golden depends on, so a
checker that passes everything is worse than none: it reads as an assurance. Each
rule is broken in turn here, on the real files, and the checker has to notice.
"""

from __future__ import annotations

import importlib.util
import json
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location(
    "check_portal_deps", ROOT / "tools" / "check-portal-deps.py"
)
if SPEC is None or SPEC.loader is None:
    raise RuntimeError("could not load check-portal-deps")
GATE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(GATE)


class PortalDepsTest(unittest.TestCase):
    def setUp(self) -> None:
        self.package = GATE.PACKAGE.read_text(encoding="utf-8")
        self.lock = GATE.LOCKFILE.read_text(encoding="utf-8")
        self.npmrc = GATE.NPMRC.read_text(encoding="utf-8")

    def check(self, package: str | None = None, lock: str | None = None, npmrc: str | None = None):
        return GATE.problems(
            self.package if package is None else package,
            self.lock if lock is None else lock,
            self.npmrc if npmrc is None else npmrc,
        )

    def mutate_lock(self, change) -> str:
        data = json.loads(self.lock)
        change(data)
        return json.dumps(data, indent=2) + "\n"

    def test_the_real_files_pass(self) -> None:
        self.assertEqual([], self.check())

    def test_a_range_in_package_json_is_noticed(self) -> None:
        broken = self.package.replace('"@playwright/test": "', '"@playwright/test": "^', 1)
        self.assertTrue(any("exact version" in p for p in self.check(package=broken)))

    def test_a_lockfile_bump_outside_the_pin_is_noticed(self) -> None:
        """The acceptance case: mutate the lockfile, the gate must fail."""

        def bump(data):
            data["packages"]["node_modules/@playwright/test"]["version"] = "1.67.0"

        problems = self.check(lock=self.mutate_lock(bump))
        self.assertTrue(any("@playwright/test" in p and "1.67.0" in p for p in problems))

    def test_a_transitive_playwright_bump_is_noticed(self) -> None:
        def bump(data):
            data["packages"]["node_modules/playwright-core"]["version"] = "1.67.0"

        problems = self.check(lock=self.mutate_lock(bump))
        self.assertTrue(any("playwright-core" in p and "1.67.0" in p for p in problems))

    def test_a_disagreeing_dependency_edge_is_noticed(self) -> None:
        def drift(data):
            data["packages"]["node_modules/playwright"]["dependencies"]["playwright-core"] = "^1.66.0"

        self.assertTrue(any("requires playwright-core" in p for p in self.check(lock=self.mutate_lock(drift))))

    def test_a_missing_integrity_hash_is_noticed(self) -> None:
        def strip(data):
            del data["packages"]["node_modules/playwright"]["integrity"]

        self.assertTrue(any("sha512" in p for p in self.check(lock=self.mutate_lock(strip))))

    def test_a_non_registry_resolution_is_noticed(self) -> None:
        def redirect(data):
            data["packages"]["node_modules/playwright-core"]["resolved"] = (
                "https://mirror.example.invalid/playwright-core-1.66.0.tgz"
            )

        self.assertTrue(any("registry.npmjs.org" in p for p in self.check(lock=self.mutate_lock(redirect))))

    def test_a_root_entry_out_of_sync_with_package_json_is_noticed(self) -> None:
        """The condition `npm ci` itself refuses on."""

        def drift(data):
            data["packages"][""]["devDependencies"]["@playwright/test"] = "^1.66.0"

        self.assertTrue(any("npm ci will refuse" in p for p in self.check(lock=self.mutate_lock(drift))))

    def test_a_missing_lockfile_entry_is_noticed(self) -> None:
        def drop(data):
            del data["packages"]["node_modules/playwright"]

        self.assertTrue(any("no entry for playwright" in p for p in self.check(lock=self.mutate_lock(drop))))

    def test_a_nested_entry_is_followed(self) -> None:
        """Playwright is also checked where it is nested under another package."""

        def nest(data):
            entry = dict(data["packages"]["node_modules/playwright-core"])
            entry["version"] = "1.50.0"
            data["packages"]["node_modules/some-tool/node_modules/playwright-core"] = entry

        self.assertTrue(
            any("some-tool/node_modules/playwright-core" in p for p in self.check(lock=self.mutate_lock(nest)))
        )

    def test_npmrc_without_ignore_scripts_is_noticed(self) -> None:
        self.assertTrue(any("ignore-scripts" in p for p in self.check(npmrc="fund=false\n")))

    def test_npmrc_with_ignore_scripts_false_is_noticed(self) -> None:
        self.assertTrue(any("ignore-scripts" in p for p in self.check(npmrc="ignore-scripts=false\n")))

    def test_unparseable_lockfile_is_noticed(self) -> None:
        self.assertTrue(self.check(lock="{ not json"))


if __name__ == "__main__":
    unittest.main()
