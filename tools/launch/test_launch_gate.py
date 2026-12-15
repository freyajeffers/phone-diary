#!/usr/bin/env python3
"""Negative controls for the v1.0.0 launch gate (tools/launch/*).

Every rule the gate claims to enforce is exercised here against a fixture that breaks it,
because a verdict that cannot say NO is not a gate. The tests need no database, no portal
and no phone: they call the pure evaluators, the evidence validators, the definition check
and the verdict rule directly, and they run in milliseconds.

Run:
    python3 tools/launch/test_launch_gate.py
"""

from __future__ import annotations

import json
import sys
import tempfile
import unittest
from datetime import date
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import checklist  # noqa: E402
import evidence as ev  # noqa: E402
import sla  # noqa: E402

TODAY = date(2026, 12, 14)


def record(gate: str, metrics: dict, *, status: str = "measured", recorded_at: str = "2026-12-10") -> ev.Record:
    return ev.Record(
        gate=gate,
        status=status,
        recorded_at=recorded_at,
        commit="a" * 40,
        summary="fixture",
        evidence=["docs/release/evidence-ledger.json"],
        metrics=metrics,
    )


class EvidenceLedgerTest(unittest.TestCase):
    def write(self, payload: object) -> Path:
        handle = tempfile.NamedTemporaryFile("w", suffix=".json", delete=False)
        handle.write(json.dumps(payload))
        handle.close()
        return Path(handle.name)

    def test_a_missing_ledger_is_an_error_not_an_empty_list(self) -> None:
        with self.assertRaises(ev.EvidenceError):
            ev.load(Path("/nonexistent/ledger.json"))

    def test_the_repository_ledger_parses_and_validates(self) -> None:
        records = ev.load(ev.DEFAULT_LEDGER)
        self.assertEqual([], ev.validate(records))

    def test_a_record_missing_a_required_key_is_refused(self) -> None:
        bad = {"gate": "HW-HIL", "status": "measured"}
        path = self.write({"schema": 1, "records": [bad]})
        with self.assertRaises(ev.EvidenceError):
            ev.load(path)

    def test_an_unknown_status_is_refused(self) -> None:
        wrong = {
            "gate": "HW-HIL",
            "status": "probably",
            "recorded_at": "2026-12-10",
            "commit": "a" * 40,
            "summary": "x",
            "evidence": ["x"],
            "metrics": {},
        }
        path = self.write({"schema": 1, "records": [wrong]})
        with self.assertRaises(ev.EvidenceError):
            ev.load(path)

    def test_empty_evidence_or_non_dict_metrics_is_refused(self) -> None:
        base = {
            "gate": "HW-HIL",
            "status": "measured",
            "recorded_at": "2026-12-10",
            "commit": "a" * 40,
            "summary": "x",
            "evidence": [],
            "metrics": {},
        }
        path = self.write({"schema": 1, "records": [base]})
        with self.assertRaises(ev.EvidenceError):
            ev.load(path)
        base["evidence"] = ["x"]
        base["metrics"] = []
        path = self.write({"schema": 1, "records": [base]})
        with self.assertRaises(ev.EvidenceError):
            ev.load(path)

    def test_latest_picks_the_newest_and_keeps_a_failed_record_visible(self) -> None:
        older = record("HW-SOAK", {}, recorded_at="2026-12-01")
        newer = record("HW-SOAK", {}, status="failed", recorded_at="2026-12-05")
        other = record("OPS-DR", {}, recorded_at="2026-12-09")
        latest = ev.latest([older, newer, other], "HW-SOAK")
        assert latest is not None
        self.assertEqual("failed", latest.status)
        self.assertIsNone(ev.latest([other], "HW-SOAK"))

    def test_validate_flags_a_duplicate_and_a_missing_absolute_path(self) -> None:
        first = record("HW-SOAK", {})
        duplicate = record("HW-SOAK", {})
        missing = ev.Record(
            "OPS-DR", "measured", "2026-12-10", "b" * 40, "s", ["/nonexistent/file.log"], {}
        )
        problems = ev.validate([first, duplicate, missing])
        self.assertTrue(any("duplicate" in p for p in problems), problems)
        self.assertTrue(any("does not exist" in p for p in problems), problems)


class EvidenceValidatorsTest(unittest.TestCase):
    def test_hil_needs_all_three_oems_and_waydroid(self) -> None:
        passing = {
            "devices": [
                {"manufacturer": "Google", "model": "Pixel 9", "api": 36, "result": "pass"},
                {"manufacturer": "Samsung", "model": "SM-F741U", "api": 35, "result": "pass"},
                {"manufacturer": "Motorola", "model": "moto g stylus", "api": 34, "result": "pass"},
            ],
            "waydroid": {"result": "pass"},
        }
        status, _, _ = checklist.hw_hil(record("HW-HIL", passing), TODAY)
        self.assertEqual("PASS", status)

        missing = dict(passing, devices=passing["devices"][:2])
        status, _, _ = checklist.hw_hil(record("HW-HIL", missing), TODAY)
        self.assertEqual("FAIL", status)

        no_waydroid = dict(passing, waydroid={"result": "not-run"})
        status, _, _ = checklist.hw_hil(record("HW-HIL", no_waydroid), TODAY)
        self.assertEqual("FAIL", status)

        failed_device = dict(
            passing,
            devices=passing["devices"][:2] + [{"manufacturer": "Motorola", "result": "fail"}],
        )
        status, _, _ = checklist.hw_hil(record("HW-HIL", failed_device), TODAY)
        self.assertEqual("FAIL", status)

    def test_soak_needs_48_hours_and_zero_crashes(self) -> None:
        self.assertEqual("PASS", checklist.hw_soak(record("HW-SOAK", {"hours": 48, "crashes": 0}), TODAY)[0])
        self.assertEqual("FAIL", checklist.hw_soak(record("HW-SOAK", {"hours": 47, "crashes": 0}), TODAY)[0])
        self.assertEqual("FAIL", checklist.hw_soak(record("HW-SOAK", {"hours": 50, "crashes": 1}), TODAY)[0])
        self.assertEqual("FAIL", checklist.hw_soak(record("HW-SOAK", {"hours": 50, "crashes": 0, "anrs": 2}), TODAY)[0])

    def test_dr_needs_under_30_minutes_intact_chain_and_a_recent_date(self) -> None:
        good = {"rto_minutes": 25, "audit_chain_intact": True}
        self.assertEqual("PASS", checklist.ops_dr(record("OPS-DR", good, recorded_at="2026-12-01"), TODAY)[0])
        self.assertEqual("FAIL", checklist.ops_dr(record("OPS-DR", {**good, "rto_minutes": 30}), TODAY)[0])
        self.assertEqual("FAIL", checklist.ops_dr(record("OPS-DR", {**good, "audit_chain_intact": False}), TODAY)[0])
        # A drill recorded more than a quarter ago is not a quarterly drill.
        self.assertEqual("FAIL", checklist.ops_dr(record("OPS-DR", good, recorded_at="2026-03-01"), TODAY)[0])

    def test_legal_signoff_needs_approval_and_california(self) -> None:
        good = {"signed_off": True, "jurisdiction": "US-California"}
        self.assertEqual("PASS", checklist.legal_wpd4(record("LEGAL-WPD4", good), TODAY)[0])
        self.assertEqual("FAIL", checklist.legal_wpd4(record("LEGAL-WPD4", {**good, "signed_off": False}), TODAY)[0])
        self.assertEqual("FAIL", checklist.legal_wpd4(record("LEGAL-WPD4", {**good, "jurisdiction": "EU"}), TODAY)[0])


class ChecklistEvaluationTest(unittest.TestCase):
    def test_absent_evidence_is_not_run_never_pass(self) -> None:
        row = next(r for r in checklist.rows() if r.id == "HW-HIL")
        outcome = checklist.evaluate_evidence(row, [], TODAY)
        self.assertEqual("NOT_RUN", outcome.status)
        self.assertIn("no measured record", outcome.measured)

    def test_a_withdrawn_or_failed_record_is_not_a_pass(self) -> None:
        row = next(r for r in checklist.rows() if r.id == "HW-SOAK")
        outcome = checklist.evaluate_evidence(row, [record("HW-SOAK", {"hours": 60, "crashes": 0}, status="withdrawn")], TODAY)
        self.assertEqual("NOT_RUN", outcome.status)

    def test_a_measured_record_is_evaluated_against_the_threshold(self) -> None:
        row = next(r for r in checklist.rows() if r.id == "HW-SOAK")
        passing = checklist.evaluate_evidence(row, [record("HW-SOAK", {"hours": 48, "crashes": 0})], TODAY)
        self.assertEqual("PASS", passing.status)
        failing = checklist.evaluate_evidence(row, [record("HW-SOAK", {"hours": 48, "crashes": 3})], TODAY)
        self.assertEqual("FAIL", failing.status)

    def test_the_verdict_is_go_only_when_every_row_passed(self) -> None:
        pass_row = checklist.Outcome("X", "technical", "t", "r", "PASS", "", "")
        fail_row = checklist.Outcome("Y", "technical", "t", "r", "FAIL", "", "")
        skip_row = checklist.Outcome("Z", "technical", "t", "r", "NOT_RUN", "", "")
        self.assertEqual("GO", checklist.verdict_for([pass_row, pass_row]))
        self.assertEqual("NO_GO", checklist.verdict_for([pass_row, fail_row]))
        self.assertEqual("NO_GO", checklist.verdict_for([pass_row, skip_row]))
        self.assertEqual("NO_GO", checklist.verdict_for([]))

    def test_a_failing_command_is_a_fail_and_a_passing_one_passes(self) -> None:
        ok = checklist.run_command(
            checklist.Row("T", "technical", "t", "r", "command", command=("python3", "-c", "raise SystemExit(0)"))
        )
        self.assertEqual("PASS", ok.status)
        bad = checklist.run_command(
            checklist.Row("T", "technical", "t", "r", "command", command=("python3", "-c", "raise SystemExit(3)"))
        )
        self.assertEqual("FAIL", bad.status)
        self.assertIn("exit 3", bad.measured)

    def test_a_missing_binary_is_a_fail_not_a_crash(self) -> None:
        outcome = checklist.run_command(
            checklist.Row("T", "technical", "t", "r", "command", command=("./definitely-not-here",))
        )
        self.assertEqual("FAIL", outcome.status)

    def test_markdown_names_the_verdict_and_every_blocker(self) -> None:
        report = {
            "verdict": "NO_GO",
            "commit": "abcdef1234567890",
            "dirty": False,
            "generated_at": "2026-12-14T00:00:00Z",
            "passed": 1,
            "failed": 1,
            "not_run": 0,
            "blockers": ["TECH-DPC"],
            "rows": [
                {
                    "id": "TECH-DPC",
                    "group": "technical",
                    "requirement": "tools/verify-dpc-manifest.sh | passes",
                    "status": "FAIL",
                    "measured": "exit 1",
                }
            ],
        }
        text = checklist.render_markdown(report)
        self.assertIn("Verdict: NO_GO", text)
        self.assertIn("`TECH-DPC`", text)
        self.assertIn("verify-dpc-manifest.sh \\| passes", text)


class DefinitionTest(unittest.TestCase):
    def test_the_repository_checklist_is_well_formed(self) -> None:
        self.assertEqual([], checklist.verify_definition())

    def test_a_duplicate_row_id_is_reported(self) -> None:
        defined = checklist.rows() + [checklist.rows()[0]]
        problems = checklist.definition_problems(defined)
        self.assertTrue(any("duplicate" in p for p in problems), problems)

    def test_an_unknown_group_and_validator_are_reported(self) -> None:
        defined = [
            checklist.Row("X-1", "made-up", "t", "r", "evidence", evidence_gate="G", validator="nope")
        ]
        problems = checklist.definition_problems(defined)
        self.assertTrue(any("unknown group" in p for p in problems), problems)
        self.assertTrue(any("unknown evidence validator" in p for p in problems), problems)

    def test_a_missing_command_script_is_reported(self) -> None:
        defined = [
            checklist.Row("X-1", "technical", "t", "r", "command", command=("./tools/not-a-script.sh",))
        ]
        problems = checklist.definition_problems(defined)
        self.assertTrue(any("command not found" in p for p in problems), problems)

    def test_dropping_a_plan_bullet_row_is_reported(self) -> None:
        defined = [row for row in checklist.rows() if row.id != "TECH-DPC"]
        problems = checklist.definition_problems(defined)
        self.assertTrue(any("TECH-DPC" in p for p in problems), problems)

    def test_an_uncovered_row_is_reported(self) -> None:
        defined = checklist.rows() + [checklist.Row("EXTRA", "technical", "t", "r", "command", command=("bash", "tools/check-ci.sh"))]
        problems = checklist.definition_problems(defined)
        self.assertTrue(any("not named by any plan coverage bullet" in p for p in problems), problems)

    def test_a_broken_ledger_is_reported_by_definition_check(self) -> None:
        handle = tempfile.NamedTemporaryFile("w", suffix=".json", delete=False)
        handle.write("{not json")
        handle.close()
        problems = checklist.definition_problems(checklist.rows(), Path(handle.name))
        self.assertTrue(any("evidence ledger" in p for p in problems), problems)

    def test_plan_bullets_cover_every_row_and_nothing_phantom(self) -> None:
        known = {row.id for row in checklist.rows()}
        covered = {row_id for ids in checklist.PLAN_COVERAGE.values() for row_id in ids}
        self.assertEqual(known, covered)


class SlaTest(unittest.TestCase):
    def test_thresholds_match_the_plan_table(self) -> None:
        self.assertEqual(200.0, sla.SSR_BUDGET_MS)
        self.assertEqual(500, sla.SUMMARY_BUDGET_BYTES)
        self.assertEqual(75.0, sla.DB_UTILISATION_BUDGET_PCT)
        self.assertEqual(15.0, sla.CONTROL_PLANE_BUDGET_MB)
        self.assertEqual(2.0, sla.BATTERY_BUDGET_PCT)
        self.assertEqual(5.0, sla.PUSH_LATENCY_BUDGET_S)
        self.assertEqual({"mrr5": 0.85, "hit1": 0.75, "hybridP95Ms": 250.0}, sla.SEARCH_BUDGETS)

    def test_every_checklist_sla_row_has_a_report_key(self) -> None:
        self.assertEqual(tuple(checklist.SLA_KEYS.values()), sla.REPORT_KEYS)

    def test_battery_without_evidence_is_not_run(self) -> None:
        row = sla.row_from_battery([])
        self.assertEqual("NOT_RUN", row.status)

    def test_battery_threshold_applies_to_both_install_modes(self) -> None:
        good = {
            "hours": 48,
            "devices": [
                {"model": "pixel", "device_owner": True, "daily_drain_percent": 1.1},
                {"model": "moto", "device_owner": False, "daily_drain_percent": 0.9},
            ],
        }
        self.assertEqual("PASS", sla.row_from_battery([record("SLA-BATTERY", good)]).status)
        no_do = {"hours": 48, "devices": [good["devices"][1]]}
        self.assertEqual("FAIL", sla.row_from_battery([record("SLA-BATTERY", no_do)]).status)
        short = {"hours": 24, "devices": good["devices"]}
        self.assertEqual("FAIL", sla.row_from_battery([record("SLA-BATTERY", short)]).status)
        drainy = {
            "hours": 48,
            "devices": [
                {"model": "pixel", "device_owner": True, "daily_drain_percent": 2.5},
                {"model": "moto", "device_owner": False, "daily_drain_percent": 0.9},
            ],
        }
        self.assertEqual("FAIL", sla.row_from_battery([record("SLA-BATTERY", drainy)]).status)

    def test_push_latency_needs_a_measured_p95_under_five_seconds(self) -> None:
        self.assertEqual("NOT_RUN", sla.row_from_push_latency([]).status)
        self.assertEqual(
            "PASS", sla.row_from_push_latency([record("SLA-PUSH-LATENCY", {"p95_seconds": 3.2, "samples": 25})]).status
        )
        self.assertEqual(
            "FAIL", sla.row_from_push_latency([record("SLA-PUSH-LATENCY", {"p95_seconds": 5.0, "samples": 25})]).status
        )
        self.assertEqual(
            "FAIL", sla.row_from_push_latency([record("SLA-PUSH-LATENCY", {"p95_seconds": 1.0, "samples": 0})]).status
        )

    def test_lifecycle_keypair_looks_like_a_key(self) -> None:
        pem, fingerprint = sla.lc.make_ed25519_keypair()
        self.assertTrue(pem.startswith("-----BEGIN PUBLIC KEY-----"))
        self.assertRegex(fingerprint, r"^[0-9a-f]{2}(:[0-9a-f]{2}){15}$")


if __name__ == "__main__":
    unittest.main(verbosity=2)
