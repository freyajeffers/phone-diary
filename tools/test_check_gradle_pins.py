#!/usr/bin/env python3
"""Negative controls for `tools/check-gradle-pins.py` (R12-SC-08).

Dependency verification is the one supply-chain gate that can be switched off inside the
file it protects, so a checker that passes everything is worse than none: it reads as an
assurance. Each rule is broken in turn here.
"""

from __future__ import annotations

import importlib.util
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location(
    "check_gradle_pins", ROOT / "tools" / "check-gradle-pins.py"
)
if SPEC is None or SPEC.loader is None:
    raise RuntimeError("could not load check-gradle-pins")
GATE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(GATE)


class GradlePinsTest(unittest.TestCase):
    def setUp(self) -> None:
        self.text = GATE.METADATA.read_text(encoding="utf-8")

    def test_the_real_file_passes(self) -> None:
        self.assertEqual([], GATE.problems(self.text))

    def test_turning_metadata_verification_off_is_noticed(self) -> None:
        broken = self.text.replace(
            "<verify-metadata>true</verify-metadata>",
            "<verify-metadata>false</verify-metadata>",
            1,
        )
        self.assertTrue(any("verify-metadata" in p for p in GATE.problems(broken)))

    def test_an_artifact_without_a_checksum_is_noticed(self) -> None:
        lines = self.text.splitlines(keepends=True)
        for index, line in enumerate(lines):
            if "<sha256 value=" in line:
                lines[index] = ""
                break
        else:  # pragma: no cover - the real file always has one
            self.fail("no sha256 element found to remove")
        broken = "".join(lines)
        self.assertTrue(broken != self.text)
        self.assertTrue(any("has no usable sha256" in p for p in GATE.problems(broken)))

    def test_an_undocumented_signature_decision_is_noticed(self) -> None:
        start = self.text.index("<!--")
        end = self.text.index("-->", start) + len("-->")
        broken = self.text[:start] + self.text[end:]
        self.assertTrue(any("verify-signatures" in p for p in GATE.problems(broken)))

    def test_a_truncated_file_is_noticed(self) -> None:
        """A file that kept only the first ten components is a pin list nobody can trust."""

        cut = 0
        for _ in range(10):
            cut = self.text.index("</component>", cut) + len("</component>")
        broken = self.text[:cut] + "\n   </components>\n</verification-metadata>\n"
        self.assertTrue(any("floor" in p for p in GATE.problems(broken)))

    def test_unparseable_xml_is_noticed(self) -> None:
        self.assertTrue(GATE.problems("<verification-metadata>"))


if __name__ == "__main__":
    unittest.main()
