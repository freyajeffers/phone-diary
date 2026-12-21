#!/usr/bin/env python3
"""Hold `docs/specs/KB-S0-5A2-contract.md` and the code it describes to each other.

The contract document is only worth having if it cannot quietly become wrong. Its
machine-readable half is `tools/witnessing_contract.py`; this test imports the shipped
modules and asserts that every table there still matches them:

* the monitor's emitted alert codes and their severities are exactly the documented ones;
* the checkpoint body's required fields, version and key pattern are the documented ones;
* the write-token scope rule names the same destructive actions and the same prefixes;
* the verifier's finding table is the same in the Python rules and the shipped page;
* the bundle's shape is the one both verifiers read, and the two bundle documents in this
  repository are not confused for each other.

A failure here means the document and the code disagree. Which of the two is right is a
decision; that they are not the same is not.

Run: `python3 tools/witness/test_witnessing_contract.py`
"""

from __future__ import annotations

import json
import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
sys.path.insert(0, str(REPO / "tools"))
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(REPO / "tools" / "verify"))

import witnessing_contract as contract  # noqa: E402

DOC = REPO / "docs" / "specs" / "KB-S0-5A2-contract.md"


class TheDocumentExists(unittest.TestCase):
    def test_the_contract_document_is_present_and_normative(self):
        self.assertTrue(DOC.is_file(), f"{DOC} is missing")
        text = DOC.read_text("utf-8")
        self.assertIn("Normative", text)
        # Every code the monitor can emit must be named in the document, or the document is
        # not a description of the thing it claims to describe.
        for code in contract.MONITOR_CODES:
            self.assertIn(code, text, f"{code} is emitted but undocumented")
        for code, _meaning in contract.VERIFIER_FINDINGS:
            self.assertIn(code, text, f"{code} is emitted but undocumented")


class TheMonitorMatches(unittest.TestCase):
    def setUp(self):
        import deadman_monitor

        self.monitor = deadman_monitor

    def test_severities_are_the_documented_ones(self):
        documented = {}
        for code, severity, _trigger in contract.MONITOR_CHECKS:
            documented.setdefault(code, set()).add(severity)
        self.assertEqual(documented["MONITOR_CANNOT_RUN"], {contract.AMBER})
        self.assertEqual(documented["REKOR_UPSTREAM_UNREACHABLE"], {contract.AMBER})
        self.assertEqual(documented["WITNESS_SILENT"], {contract.AMBER, contract.RED})
        for code, severities in documented.items():
            if code in ("WITNESS_SILENT",):
                continue
            self.assertEqual(len(severities), 1, code)

    def test_the_thresholds_are_the_documented_ones(self):
        self.assertEqual(self.monitor.SILENT_AMBER_HOURS, 3)
        self.assertEqual(self.monitor.SILENT_REPEAT_HOURS, 12)
        self.assertEqual(self.monitor.SILENT_RED_HOURS, 24)
        self.assertEqual(self.monitor.PENDING_RETRY_LIMIT, 6)
        self.assertEqual(self.monitor.PENDING_RETRY_HOURS, 12)
        self.assertEqual(self.monitor.DEFAULT_WINDOW, 20)
        self.assertEqual(self.monitor.DEFAULT_RETENTION_DAYS, 90)
        self.assertEqual(self.monitor.FUTURE_DATED_TOLERANCE.total_seconds(), 15 * 60)

    def test_the_exit_codes_are_the_documented_ones(self):
        self.assertEqual(self.monitor.EXIT_OK, contract.EXIT_OK)
        self.assertEqual(self.monitor.EXIT_RED, contract.EXIT_RED)
        self.assertEqual(self.monitor.EXIT_CANNOT_RUN, contract.EXIT_CANNOT_RUN)

    def test_every_emitted_code_is_in_the_table(self):
        import re

        source = (HERE / "deadman_monitor.py").read_text("utf-8")
        # Every alert is constructed as Alert("<CODE>", <SEVERITY>, ...): collect those and
        # refuse a code the contract document does not name.
        emitted = {
            match.group(1)
            for match in re.finditer(r'"([A-Z][A-Z0-9_]{3,})",\s*(?:RED|AMBER|GREEN)', source)
        }
        self.assertTrue(emitted, "no alert codes found in the monitor source")
        self.assertEqual(emitted - set(contract.MONITOR_CODES), set())
        self.assertEqual(set(contract.MONITOR_CODES) - emitted, set())


class TheCheckpointMatches(unittest.TestCase):
    def setUp(self):
        import checkpoint

        self.checkpoint = checkpoint

    def test_required_fields(self):
        self.assertEqual(tuple(self.checkpoint.REQUIRED_FIELDS), contract.CHECKPOINT_REQUIRED_FIELDS)

    def test_version(self):
        body = self.checkpoint.genesis_body("9f2c1d0a4b6e8c31", 0, "0" * 64, "2026-12-13T17:00:00Z")
        self.assertEqual(body["v"], contract.CHECKPOINT_VERSION)

    def test_key_pattern(self):
        self.assertEqual(self.checkpoint.KEY_PATTERN.pattern, contract.KEY_PATTERN)
        self.assertEqual(
            self.checkpoint.key_for("9f2c1d0a4b6e8c31", 7),
            "checkpoints/9f2c1d0a4b6e8c31/chk_000000000007.json",
        )

    def test_genesis_points_at_zeroes(self):
        body = self.checkpoint.genesis_body("9f2c1d0a4b6e8c31", 0, "0" * 64, "2026-12-13T17:00:00Z")
        self.assertEqual(body["prev_checkpoint_sha256"], "0" * 64)


class TheTokenScopeMatches(unittest.TestCase):
    def setUp(self):
        import worm_store

        self.worm_store = worm_store

    def test_prefixes(self):
        self.assertEqual(
            self.worm_store.allowed_prefixes("9f2c1d0a4b6e8c31"),
            tuple(prefix.format(family_hash="9f2c1d0a4b6e8c31") for prefix in contract.ALLOWED_WRITE_PREFIXES),
        )

    def test_destructive_actions(self):
        self.assertEqual(tuple(sorted(self.worm_store.DESTRUCTIVE_ACTIONS)), tuple(sorted(contract.DESTRUCTIVE_ACTIONS)))


class TheVerifierMatches(unittest.TestCase):
    def setUp(self):
        import bundle

        self.bundle = bundle

    def test_python_findings_are_the_documented_ones(self):
        documented = dict(contract.VERIFIER_FINDINGS)
        self.assertEqual(set(self.bundle.SENTENCES), set(documented))
        for code, sentence in self.bundle.SENTENCES.items():
            self.assertTrue(sentence, code)

    def test_exit_codes(self):
        import verify_bundle

        self.assertEqual(verify_bundle.EXIT_VERIFIED, contract.VERIFIER_EXIT_VERIFIED)
        self.assertEqual(verify_bundle.EXIT_FINDING, contract.VERIFIER_EXIT_FINDING)
        self.assertEqual(verify_bundle.EXIT_UNREADABLE, contract.VERIFIER_EXIT_UNREADABLE)

    def test_bundle_version(self):
        self.assertEqual(self.bundle.BUNDLE_VERSION, contract.BUNDLE_VERSION)

    def test_the_page_carries_the_same_sentences(self):
        page = (HERE.parent / "verify" / "verify.html").read_text("utf-8")
        for code, sentence in self.bundle.SENTENCES.items():
            self.assertIn(code, page, code)
            self.assertIn(sentence.replace('"', '\\"'), page, code)

    def test_the_export_document_is_not_this_bundle(self):
        # `rpc_verification_bundle_v1` returns a different document (verified by
        # tools/verify-family-chain.mjs); the verifiers here read only the mapped shape.
        self.assertNotIn("witness_checkpoints", contract.FAMILY_CHAIN_BUNDLE_KEYS)
        self.assertIn("witness", contract.FAMILY_CHAIN_BUNDLE_KEYS)
        self.assertEqual(contract.EXPORT_TO_BUNDLE["witness.checkpoints"], "witness_checkpoints")
        self.assertEqual(contract.EXPORT_TO_BUNDLE["sync_proofs"], "device_sync_proofs")

    def test_shared_fixture_file_satisfies_the_documented_shape(self):
        fixtures = json.loads((HERE.parent / "verify" / "fixtures" / "bundles.json").read_text("utf-8"))
        valid = fixtures["bundles"]["valid"]
        for key in contract.BUNDLE_KEYS_READ:
            self.assertIn(key, valid, key)
        self.assertIn("summary", valid, "real exports carry a summary; the contract says it is ignored")


if __name__ == "__main__":
    unittest.main()
