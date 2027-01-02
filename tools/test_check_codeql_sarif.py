#!/usr/bin/env python3
"""Offline unit tests for tools/check_codeql_sarif.py."""

from __future__ import annotations

import contextlib
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import check_codeql_sarif as gate


def _write_sarif(directory: Path, name: str, results: list[dict], rules: list[dict] | None = None) -> Path:
    payload = {
        "version": "2.1.0",
        "runs": [
            {
                "tool": {
                    "driver": {
                        "name": "CodeQL",
                        "rules": rules or [],
                    }
                },
                "results": results,
            }
        ],
    }
    target = directory / name
    target.write_text(json.dumps(payload), encoding="utf-8")
    return target


def _result(rule_id: str, path: str, line: int, message: str = "Alert", level: str | None = "warning", suppressions: list[dict] | None = None) -> dict:
    item: dict = {
        "ruleId": rule_id,
        "message": {"text": message},
        "locations": [
            {
                "physicalLocation": {
                    "artifactLocation": {"uri": path},
                    "region": {"startLine": line},
                }
            }
        ],
    }
    if level is not None:
        item["level"] = level
    if suppressions is not None:
        item["suppressions"] = suppressions
    return item


def _dismissed(rule_id: str, path: str, line: int, message: str = "Alert", category: str = "/language:javascript-typescript") -> dict:
    return {
        "number": 1,
        "state": "dismissed",
        "rule": {"id": rule_id},
        "most_recent_instance": {
            "category": category,
            "location": {"path": path, "start_line": line},
            "message": {"text": message},
        },
    }


class CheckCodeqlSarifTests(unittest.TestCase):
    def test_clean_sarif_passes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            sarif_dir = Path(tmp)
            _write_sarif(sarif_dir, "python.sarif", [])
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rc = gate.main(["--sarif-dir", str(sarif_dir)])
            self.assertEqual(rc, 0)
            self.assertIn("CodeQL SARIF gate: PASS", buf.getvalue())

    def test_missing_sarif_files_fails_closed(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            err = io.StringIO()
            with contextlib.redirect_stderr(err):
                rc = gate.main(["--sarif-dir", tmp])
            self.assertEqual(rc, 1)
            self.assertIn("no .sarif files found", err.getvalue())

    def test_new_finding_fails_with_annotation(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            sarif_dir = Path(tmp)
            _write_sarif(
                sarif_dir,
                "python.sarif",
                [_result("py/sql-injection", "./tools/demo.py", 42, "Untrusted SQL query", level="error")],
            )
            err = io.StringIO()
            with contextlib.redirect_stderr(err):
                rc = gate.main(["--sarif-dir", str(sarif_dir)])
            self.assertEqual(rc, 1)
            self.assertIn(
                "::error file=tools/demo.py,line=42,title=CodeQL (py/sql-injection)::[error] Untrusted SQL query",
                err.getvalue(),
            )

    def test_dismissed_alert_exact_and_line_shifted_consumes_one_for_one(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            sarif_dir = root / "sarif"
            sarif_dir.mkdir()
            dismissed_path = root / "dismissed.json"
            dismissed_path.write_text(
                json.dumps(
                    [
                        _dismissed("js/file-access-to-http", "tools/embed-events.mjs", 44, "Network send of file data"),
                    ]
                ),
                encoding="utf-8",
            )

            # Exact line match passes.
            _write_sarif(
                sarif_dir,
                "js.sarif",
                [_result("js/file-access-to-http", "tools/embed-events.mjs", 44, "Network send of file data")],
            )
            self.assertEqual(
                gate.main([
                    "--sarif-dir", str(sarif_dir),
                    "--dismissed-json", str(dismissed_path),
                    "--category", "/language:javascript-typescript",
                ]),
                0,
            )

            # Pure line shift with identical message still matches 1-for-1 and passes.
            _write_sarif(
                sarif_dir,
                "js.sarif",
                [_result("js/file-access-to-http", "tools/embed-events.mjs", 51, "Network send of file data")],
            )
            self.assertEqual(
                gate.main([
                    "--sarif-dir", str(sarif_dir),
                    "--dismissed-json", str(dismissed_path),
                    "--category", "/language:javascript-typescript",
                ]),
                0,
            )

            # Adding a second finding in the same file must fail closed.
            _write_sarif(
                sarif_dir,
                "js.sarif",
                [
                    _result("js/file-access-to-http", "tools/embed-events.mjs", 44, "Network send of file data"),
                    _result("js/file-access-to-http", "tools/embed-events.mjs", 88, "Network send of file data"),
                ],
            )
            err = io.StringIO()
            with contextlib.redirect_stderr(err):
                rc = gate.main([
                    "--sarif-dir", str(sarif_dir),
                    "--dismissed-json", str(dismissed_path),
                    "--category", "/language:javascript-typescript",
                ])
            self.assertEqual(rc, 1)
            self.assertIn("line=88", err.getvalue())

    def test_sarif_suppressions_honor_accepted_only(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            sarif_dir = Path(tmp)
            _write_sarif(
                sarif_dir,
                "actions.sarif",
                [
                    _result("actions/unpinned-tag", ".github/workflows/ci.yml", 10, suppressions=[{"kind": "inSource", "status": "accepted"}]),
                    _result("actions/unpinned-tag", ".github/workflows/ci.yml", 12, suppressions=[{"kind": "inSource"}]),
                ],
            )
            self.assertEqual(gate.main(["--sarif-dir", str(sarif_dir)]), 0)

            _write_sarif(
                sarif_dir,
                "actions.sarif",
                [
                    _result("actions/unpinned-tag", ".github/workflows/ci.yml", 14, suppressions=[{"kind": "external", "status": "underReview"}]),
                ],
            )
            err = io.StringIO()
            with contextlib.redirect_stderr(err):
                rc = gate.main(["--sarif-dir", str(sarif_dir)])
            self.assertEqual(rc, 1)
            self.assertIn("line=14", err.getvalue())


if __name__ == "__main__":
    unittest.main()
