#!/usr/bin/env python3
"""Negative controls for tools/fdroid_next_version_code.py.

Every case is a way the reader could quietly return a number that is already
published: an empty package, a malformed code, a missing index. Each must fail
closed, and the healthy case must pick the maximum rather than the last entry.
"""

from __future__ import annotations

import contextlib
import io
import json
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "tools"))

import fdroid_next_version_code as reader  # noqa: E402

PACKAGE = "com.jeffers.phonediary"


def index_with(codes: list[object]) -> dict:
    return {
        "packages": {
            PACKAGE: {
                "versions": {
                    f"v{i}": {"manifest": {"versionCode": code, "versionName": "0.0"}}
                    for i, code in enumerate(codes)
                }
            }
        }
    }


class PublishedCodesTest(unittest.TestCase):
    def test_picks_the_maximum_not_the_last(self) -> None:
        index = index_with([2026121611, 2026120608, 2026121515])
        self.assertEqual(max(reader.published_codes(index, PACKAGE)), 2026121611)

    def test_numeric_strings_are_read_as_numbers(self) -> None:
        self.assertEqual(reader.published_codes(index_with(["2026121601"]), PACKAGE), [2026121601])

    def test_missing_package_fails_closed(self) -> None:
        with self.assertRaises(SystemExit):
            reader.published_codes({"packages": {}}, PACKAGE)

    def test_empty_versions_fails_closed(self) -> None:
        with self.assertRaises(SystemExit):
            reader.published_codes(index_with([]), PACKAGE)

    def test_malformed_code_fails_closed(self) -> None:
        with self.assertRaises(SystemExit):
            reader.published_codes(index_with(["not-a-code"]), PACKAGE)

    def test_zero_code_fails_closed(self) -> None:
        with self.assertRaises(SystemExit):
            reader.published_codes(index_with([0]), PACKAGE)


class MainTest(unittest.TestCase):
    def write(self, payload: object) -> Path:
        handle = tempfile.NamedTemporaryFile("w", suffix=".json", delete=False, encoding="utf-8")
        with handle:
            json.dump(payload, handle)
        self.addCleanup(Path(handle.name).unlink)
        return Path(handle.name)

    def run_main(self, path: Path) -> tuple[int, str, str]:
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = reader.main(["--index", str(path), "--package", PACKAGE])
        return code, out.getvalue(), err.getvalue()

    def test_prints_shell_assignments(self) -> None:
        code, out, _ = self.run_main(self.write(index_with([2026121611, 2026121516])))
        self.assertEqual(code, 0)
        self.assertEqual(out.splitlines(), [
            "PD_PUBLISHED_VERSION_CODE=2026121611",
            "PD_NEXT_VERSION_CODE=2026121612",
        ])

    def test_invalid_json_fails_closed(self) -> None:
        path = self.write([])
        path.write_text("{not json", encoding="utf-8")
        with self.assertRaises(SystemExit):
            self.run_main(path)


if __name__ == "__main__":
    unittest.main()
