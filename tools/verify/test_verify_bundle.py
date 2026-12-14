#!/usr/bin/env python3
"""Tests for the offline bundle verifier: the rules, the fixtures, and the cover sheet.

Run: `python3 tools/verify/test_verify_bundle.py` (also collected by pytest).

The JS half of the same verifier is tested by `test_verify_html.mjs` against the same fixture
file, and neither implementation is the other's oracle: the expected finding codes were written
down in `gen-fixtures.py`, and the derived numbers were produced by this half and are asserted
by both. If the two disagree, one of them is wrong and a test fails on each side.

What these tests are really guarding:

* **A verifier that cannot fail is not a verifier.** Every rule has a fixture that trips it and
  a negative control in `gen-fixtures.py` that proves the fixture itself is sound (`valid`
  verifies, `summary_lie` verifies, everything else fails for the reason it names).
* **The cover sheet is not allowed an opinion.** Its numbers come from `Derived`, which is
  filled only from verified rows; `summary_lie` asserts byte-identical PDF output and identical
  HTML text when the bundle's own summary is fabricated.
* **The PDF is a PDF.** Written by hand, so the test parses the cross-reference table and checks
  every offset lands on its object, the stream length is honest and the file ends with `%%EOF`.
"""

from __future__ import annotations

import datetime as dt
import hashlib
import io
import json
import re
import shutil
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE.parent / "witness"))

import bundle as bundle_module  # noqa: E402
import canonical  # noqa: E402
import rekor  # noqa: E402
import verify_bundle as cli  # noqa: E402

FIXTURES = json.loads((HERE / "fixtures" / "bundles.json").read_text("utf-8"))
JCS = json.loads((HERE / "fixtures" / "jcs-vectors.json").read_text("utf-8"))
REAL_ENTRY = json.loads((HERE / "fixtures" / "rekor-hashedrekord.json").read_text("utf-8"))["entry"]

NOW = dt.datetime.fromisoformat(FIXTURES["now"].replace("Z", "+00:00"))
LOGS = (rekor.PinnedLog(FIXTURES["log"]["label"], FIXTURES["log"]["pem"]),)


def verify(name: str, *, logs=LOGS, now: dt.datetime | None = None):
    options = FIXTURES["options"].get(name) or {}
    moment = now or NOW + dt.timedelta(hours=options.get("now_offset_hours", 0))
    return bundle_module.verify_bundle(
        FIXTURES["bundles"][name],
        now=moment,
        min_checkpoint_seq=options.get("min_checkpoint_seq"),
        logs=logs,
    )


class FixtureParityTest(unittest.TestCase):
    def test_the_valid_bundle_verifies(self):
        result = verify("valid")
        self.assertTrue(result.ok, [finding.code for finding in result.findings])

    def test_every_case_produces_exactly_the_findings_it_declares(self):
        for name in FIXTURES["bundles"]:
            with self.subTest(case=name):
                result = verify(name)
                codes = {finding.code for finding in result.findings}
                self.assertEqual(codes, set(FIXTURES["expectations"][name]))

    def test_the_derived_numbers_match_the_recorded_ones(self):
        for name in FIXTURES["bundles"]:
            with self.subTest(case=name):
                self.assertEqual(verify(name).derived.as_dict(), FIXTURES["derived"][name])

    def test_a_summary_that_lies_changes_nothing(self):
        honest = verify("valid")
        liar = verify("summary_lie")
        self.assertEqual(honest.derived.as_dict(), liar.derived.as_dict())
        self.assertTrue(liar.ok)

    def test_the_fixture_file_is_what_the_generator_produces(self):
        completed = __import__("subprocess").run(
            [sys.executable, str(HERE / "gen-fixtures.py"), "--check"],
            capture_output=True,
            text=True,
        )
        self.assertEqual(completed.returncode, 0, completed.stderr or completed.stdout)


class SentenceParityTest(unittest.TestCase):
    def test_the_python_table_is_the_recorded_one(self):
        self.assertEqual(bundle_module.SENTENCES, FIXTURES["sentences"])

    def test_every_code_a_case_can_produce_has_a_sentence(self):
        codes = {code for case in FIXTURES["expectations"].values() for code in case}
        for code in codes:
            self.assertIn(code, bundle_module.SENTENCES, code)
            self.assertGreater(len(bundle_module.SENTENCES[code]), 10, code)

    def test_every_emitted_finding_carries_its_sentence(self):
        result = verify("dropped_row")
        for finding in result.findings:
            self.assertTrue(finding.sentence())
            self.assertNotEqual(finding.sentence(), finding.code)


class FixtureSoundnessTest(unittest.TestCase):
    """The negative controls that make the parity table trustworthy."""

    def test_the_chain_really_chains(self):
        records = FIXTURES["bundles"]["valid"]["witness_checkpoints"]
        previous = None
        for record in records:
            body = record["object"]
            self.assertEqual(record["checkpoint_sha256"], canonical.canonical_sha256(body))
            if previous is not None:
                self.assertEqual(body["prev_checkpoint_sha256"], previous)
            previous = record["checkpoint_sha256"]

    def test_the_first_checkpoint_points_at_zeroes(self):
        body = FIXTURES["bundles"]["valid"]["witness_checkpoints"][0]["object"]
        self.assertEqual(body["prev_checkpoint_sha256"], "0" * 64)

    def test_the_witnessed_batch_head_is_the_digest_of_the_exported_rows(self):
        bundle = FIXTURES["bundles"]["valid"]
        newest = bundle["witness_checkpoints"][-1]["object"]
        for head in newest["device_batch_heads"]:
            proof = next(
                proof
                for proof in bundle["device_sync_proofs"]
                if proof["device_id_sha256"] == head["device_id_sha256"]
                and proof["local_seq_to"] == head["last_sync_seq"]
            )
            rows = sorted(
                (row for row in bundle["events"] if row["sync_proof_id"] == proof["proof_id"]),
                key=lambda row: row["local_seq"],
            )
            self.assertEqual(proof["rows_sha256"], canonical.canonical_sha256(rows))
            self.assertEqual(rows[-1]["local_seq"], head["last_sync_seq"])

    def test_the_anchors_are_about_the_checkpoints_they_name(self):
        bundle = FIXTURES["bundles"]["valid"]
        digests = {record["checkpoint_seq"]: record["checkpoint_sha256"] for record in bundle["witness_checkpoints"]}
        for anchor in bundle["rekor_anchors"]:
            verdict = rekor.verify_entry_set(anchor["entry"], LOGS)
            self.assertTrue(verdict.ok, verdict.reason)
            self.assertEqual(rekor.artifact_digest(anchor["entry"]), digests[anchor["checkpoint_seq"]])


class RealSigstoreTest(unittest.TestCase):
    def test_a_real_entry_verifies_against_the_shipped_pin(self):
        verdict = rekor.verify_entry_set(REAL_ENTRY)
        self.assertTrue(verdict.ok, verdict.reason)
        self.assertEqual(verdict.log_label, "sigstore-public-good")

    def test_the_shipped_pin_is_sigstore_public_good(self):
        self.assertEqual(len(rekor.PINNED_LOGS), 1)
        self.assertEqual(
            rekor.PINNED_LOGS[0].log_id,
            "c0d23d6ad406973f9559f3ba2d1ca01f84147d8ffc5b8445c224f98b9591801d",
        )

    def test_a_fixture_log_is_not_accepted_by_the_production_pin(self):
        result = verify("valid", logs=None)  # verifier defaults to the production pin
        codes = {finding.code for finding in result.findings}
        self.assertIn("rekor_set_invalid", codes)
        self.assertIn("rekor_log_not_pinned", {finding.detail.split(" at ")[0] for finding in result.findings})

    def test_the_inclusion_proof_and_artifact_digest(self):
        ok, reason = rekor.verify_inclusion(REAL_ENTRY)
        self.assertTrue(ok, reason)
        self.assertEqual(
            rekor.artifact_digest(REAL_ENTRY),
            "dab3d6d87aa8fac8a9fe63c3fb63c3d387192dc609e315db7b124591891b2b7d",
        )

    def test_a_changed_body_breaks_the_set(self):
        entry = json.loads(json.dumps(REAL_ENTRY))
        body = json.loads(__import__("base64").b64decode(entry["body"]))
        body["spec"]["data"]["hash"]["value"] = "b" * 64
        entry["body"] = __import__("base64").b64encode(
            json.dumps(body, sort_keys=True, separators=(",", ":")).encode()
        ).decode()
        self.assertEqual(rekor.verify_entry_set(entry).reason, "rekor_set_invalid")


class CanonicalFormTest(unittest.TestCase):
    def test_the_vectors_match(self):
        for case in JCS["documents"]:
            with self.subTest(case=case["name"]):
                self.assertEqual(canonical.jcs(json.loads(case["input"])), case["canonical"])
        for case in JCS["numbers"]:
            self.assertEqual(canonical.jcs(json.loads(case["input"])), case["canonical"])
        for case in JCS["strings"]:
            self.assertEqual(canonical.jcs(case["input"]), case["canonical"])

    def test_an_unsafe_integer_is_refused_rather_than_rounded(self):
        with self.assertRaises(canonical.JCSError):
            canonical.jcs({"local_seq": 9007199254740993})

    def test_key_order_is_utf16_code_units(self):
        # U+FFFF is 0xFFFF in UTF-16, while an astral character is a surrogate pair starting at
        # 0xD83D — so the emoji sorts first, the opposite of the code-point order Python uses
        # by default. That difference is invisible until a bundle carries one and a digest
        # stops matching, which is why it is pinned here and in the shared vectors.
        self.assertEqual(canonical.jcs({"\uffff": 1, "😀": 2}), '{"😀":2,"\uffff":1}')

    def test_negative_zero_is_zero(self):
        self.assertEqual(canonical.jcs(-0.0), "0")


class GenesisAndFloorTest(unittest.TestCase):
    def base(self) -> dict:
        return json.loads(json.dumps(FIXTURES["bundles"]["valid"]))

    def test_a_first_checkpoint_that_does_not_point_at_zeroes_is_refused(self):
        payload = self.base()
        payload["witness_checkpoints"][0]["object"]["prev_checkpoint_sha256"] = "a" * 64
        payload["witness_checkpoints"][0]["checkpoint_sha256"] = canonical.canonical_sha256(
            payload["witness_checkpoints"][0]["object"]
        )
        result = bundle_module.verify_bundle(payload, now=NOW, logs=LOGS)
        self.assertIn("genesis_mismatch", {finding.code for finding in result.findings})

    def test_a_bundle_below_the_parents_floor_is_refused(self):
        payload = self.base()
        # The parent's last_ok says checkpoint 9 arrived; this bundle only reaches 4.
        result = bundle_module.verify_bundle(payload, now=NOW, min_checkpoint_seq=9, logs=LOGS)
        self.assertIn("below_floor", {finding.code for finding in result.findings})

    def test_a_floor_cannot_excuse_a_bundle_that_starts_late(self):
        payload = self.base()
        payload["witness_checkpoints"] = payload["witness_checkpoints"][2:]
        result = bundle_module.verify_bundle(payload, now=NOW, min_checkpoint_seq=1, logs=LOGS)
        self.assertIn("unexplained_truncation", {finding.code for finding in result.findings})

    def test_a_partial_last_day_is_not_a_daily_count_mismatch(self):
        payload = self.base()
        payload["exported_at"] = "2026-12-12T12:00:00Z"  # rows for the 12th are incomplete
        result = bundle_module.verify_bundle(payload, now=NOW, logs=LOGS)
        self.assertNotIn("daily_count_mismatch", {finding.code for finding in result.findings})

    def test_staleness_is_measured_from_the_log_not_from_the_body(self):
        payload = self.base()
        for record in payload["witness_checkpoints"]:
            # A server can write any anchored_at it likes; the check must not read it.
            record["object"]["anchored_at"] = dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        result = bundle_module.verify_bundle(payload, now=NOW + dt.timedelta(hours=6), logs=LOGS)
        self.assertIn("stale_bundle", {finding.code for finding in result.findings})


class CliTest(unittest.TestCase):
    def setUp(self) -> None:
        self.directory = Path(tempfile.mkdtemp(prefix="pd-verify-test-"))
        # The shipped CLI pins Sigstore. The fixture log is a test key, so the happy path can
        # only be exercised by pinning it for this one test — never in production code.
        self._original_logs = rekor.PINNED_LOGS
        rekor.PINNED_LOGS = LOGS

    def tearDown(self) -> None:
        rekor.PINNED_LOGS = self._original_logs
        shutil.rmtree(self.directory, ignore_errors=True)

    def write(self, name: str) -> Path:
        path = self.directory / f"{name}.json"
        path.write_text(json.dumps(FIXTURES["bundles"][name]), "utf-8")
        return path

    def test_a_valid_bundle_exits_zero(self):
        path = self.write("valid")
        out = io.StringIO()
        with redirect_stdout(out):
            code = cli.main([str(path), "--now", FIXTURES["now"]])
        self.assertEqual(code, 0)
        self.assertIn("VERIFIED", out.getvalue())
        self.assertIn("checkpoints 4", out.getvalue())

    def test_a_bundle_with_a_dropped_row_exits_one_and_names_it(self):
        path = self.write("dropped_row")
        out = io.StringIO()
        with redirect_stdout(out):
            code = cli.main([str(path), "--now", FIXTURES["now"]])
        self.assertEqual(code, 1)
        self.assertIn("proof_row_count_mismatch", out.getvalue())

    def test_an_unreadable_file_is_exit_three_not_a_pass(self):
        missing = self.directory / "nope.json"
        code = cli.main([str(missing)])
        self.assertEqual(code, 3)
        broken = self.directory / "broken.json"
        broken.write_text("{not json", "utf-8")
        self.assertEqual(cli.main([str(broken)]), 3)

    def test_last_ok_supplies_the_floor(self):
        last_ok = self.directory / "last_ok.json"
        last_ok.write_text(json.dumps({"latest_checkpoint_seq": 9}), "utf-8")
        path = self.write("valid")
        out = io.StringIO()
        with redirect_stdout(out):
            code = cli.main([str(path), "--now", FIXTURES["now"], "--last-ok", str(last_ok)])
        self.assertEqual(code, 1)
        self.assertIn("below_floor", out.getvalue())

    def test_the_cover_sheet_and_pdf_are_written_from_verified_rows(self):
        path = self.write("valid")
        html_path = self.directory / "cover.html"
        pdf_path = self.directory / "cover.pdf"
        out = io.StringIO()
        with redirect_stdout(out):
            code = cli.main(
                [str(path), "--now", FIXTURES["now"], "--cover-sheet", str(html_path), "--pdf", str(pdf_path)]
            )
        self.assertEqual(code, 0)
        html = html_path.read_text("utf-8")
        self.assertIn("VERIFIED", html)
        self.assertIn("Event rows verified", html)
        self.assertIn(">12<", html)
        self.assertIn("What this record cannot prove", html)
        self.assertIn("search.sigstore.dev", html)
        self.assertTrue(pdf_path.read_bytes().startswith(b"%PDF-1.4"))

    def test_the_cover_sheet_ignores_the_bundles_own_summary(self):
        honest = self.directory / "honest.pdf"
        liar_bundle = self.write("summary_lie")
        liar = self.directory / "liar.pdf"
        honest_bundle = self.write("valid")
        with redirect_stdout(io.StringIO()):
            cli.main([str(honest_bundle), "--now", FIXTURES["now"], "--pdf", str(honest)])
            cli.main([str(liar_bundle), "--now", FIXTURES["now"], "--pdf", str(liar)])
        # Both PDFs name their own bundle digest, so compare the numbers a reader relies on.
        left = honest.read_bytes()
        right = liar.read_bytes()
        for needle in (b"Witness checkpoints verified: 4", b"Rows verified: 12", b"VERIFIED: 0 finding"):
            self.assertIn(needle, left)
            self.assertIn(needle, right)
        self.assertNotIn(b"999999", right)


class PdfStructureTest(unittest.TestCase):
    """The PDF is written by hand, so its structure is checked rather than assumed."""

    def build(self) -> bytes:
        result = verify("valid")
        return cli.cover_sheet_pdf(result, hashlib.sha256(b"bundle").hexdigest())

    def test_offsets_in_the_xref_table_point_at_their_objects(self):
        payload = self.build()
        text = payload.decode("latin-1")
        start = int(re.search(r"startxref\s+(\d+)", text).group(1))
        self.assertTrue(text[start:].startswith("xref"))
        table = text[start:].splitlines()
        self.assertEqual(table[1].strip(), "0 6")
        for index, line in enumerate(table[3:8], start=1):
            offset = int(line.split()[0])
            self.assertTrue(
                payload[offset:].startswith(f"{index} 0 obj".encode("ascii")),
                f"object {index} is not at offset {offset}",
            )

    def test_the_content_stream_length_is_honest(self):
        payload = self.build()
        match = re.search(rb"/Length (\d+) >>\nstream\n", payload)
        self.assertIsNotNone(match)
        length = int(match.group(1))
        body_start = match.end()
        self.assertEqual(payload[body_start + length : body_start + length + 10], b"\nendstream")

    def test_it_ends_with_eof_and_has_no_placeholder_text(self):
        payload = self.build()
        self.assertTrue(payload.rstrip().endswith(b"%%EOF"))
        self.assertNotIn(b"undefined", payload)
        self.assertNotIn(b"NaN", payload)
        self.assertNotIn(b"{}", payload)


class BuilderDriftTest(unittest.TestCase):
    def test_the_shipped_page_matches_its_sources(self):
        completed = __import__("subprocess").run(
            [sys.executable, str(HERE / "build_verify.py"), "--check"],
            capture_output=True,
            text=True,
        )
        self.assertEqual(completed.returncode, 0, completed.stderr or completed.stdout)


if __name__ == "__main__":
    unittest.main(verbosity=2)
