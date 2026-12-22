#!/usr/bin/env python3
"""Negative controls for `tools/release_audit.py`.

A source rule that cannot fail is decoration. For every rule the audit applies to
`tools/build-release.sh`, this suite breaks exactly that property in a copy of the script
and asserts the rule notices — and that the untouched script passes.
"""

from __future__ import annotations

import importlib.util
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location("release_audit", ROOT / "tools" / "release_audit.py")
if SPEC is None or SPEC.loader is None:
    raise RuntimeError("could not load release_audit")
AUDIT = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(AUDIT)


class ReleaseAuditTest(unittest.TestCase):
    def setUp(self) -> None:
        self.text = AUDIT.SCRIPT.read_text(encoding="utf-8")
        self.qr_text = AUDIT.QR_WORKFLOW.read_text(encoding="utf-8")

    def test_the_release_script_keeps_every_rule(self) -> None:
        self.assertEqual([], AUDIT.audit(self.text))

    def test_the_signed_release_workflow_keeps_every_qr_rule(self) -> None:
        self.assertEqual([], AUDIT.audit(self.qr_text, AUDIT.QR_RULES))

    def test_every_rule_can_fail(self) -> None:
        for target_text, rules in ((self.text, AUDIT.RULES), (self.qr_text, AUDIT.QR_RULES)):
            for rule in rules:
                with self.subTest(rule=rule.name):
                    broken = rule.break_it(target_text)
                    self.assertNotEqual(
                        broken, target_text, f"{rule.name}: its mutation changed nothing"
                    )
                    problems = rule.problems(broken)
                    self.assertTrue(
                        problems,
                        f"{rule.name}: the rule did not notice its own mutation",
                    )
                    self.assertTrue(all(p.startswith(rule.name) for p in problems))

    def test_prose_is_not_code(self) -> None:
        """A comment that names a bad pattern must not trip the rule about it."""

        commented = (
            "# never use set -a here, and never keytool -storepass value\n"
            "# source \"$CFG\" is what this replaces\n" + self.text
        )
        self.assertEqual([], AUDIT.audit(commented))

    def test_removing_the_rejection_helper_is_noticed(self) -> None:
        without_helper = self.text.replace("reject_apk() {", "leave_it_alone() {", 1)
        self.assertTrue(any("reject_apk" in p for p in AUDIT.audit(without_helper)))


if __name__ == "__main__":
    unittest.main()
