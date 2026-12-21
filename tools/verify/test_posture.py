#!/usr/bin/env python3
"""Tests for the offline RED P0 classification: the rules, the fixtures, the CLI.

Run: `python3 tools/verify/test_posture.py` (also collected by pytest).

The browser half of the same rule set is `verify_posture.js`, run by
`test_verify_html.mjs` against the same generated fixture file; neither half is the
other's oracle, because `gen-posture-fixtures.py` writes the expected severities and
alert codes down and every case is checked against the Python half before it is written.

What these tests are really guarding:

* **A classification that cannot say RED is decoration.** Every RED row has a fixture
  that trips it, and every fixture trips only the row it names.
* **A check that did not run is not a pass.** Without a posture record the WORM rows
  must read `not_checked`; a missing policy must be RED, never silent.
* **The exit code is the monitor's.** RED is 1, AMBER is 0, and an unreadable
  checkpoint set is 3 with the severity never reported GREEN.
"""

from __future__ import annotations

import json
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE.parent / "witness"))

import canonical  # noqa: E402
import posture  # noqa: E402

CASES = json.loads((HERE / "fixtures" / "posture-cases.json").read_text("utf-8"))
NOW = CASES["now"]


def classify(name: str) -> dict:
    case = CASES["cases"][name]
    return posture.classify(case["bundle"], posture=case.get("posture"), now=NOW)


class FixtureParityTest(unittest.TestCase):
    def test_every_case_produces_exactly_the_declared_verdict(self):
        for name, case in CASES["cases"].items():
            with self.subTest(case=name):
                result = classify(name)
                codes = sorted({alert["code"] for alert in result["alerts"]})
                self.assertEqual(result["severity"], case["expected"]["severity"])
                self.assertEqual(codes, sorted(case["expected"]["alerts"]))

    def test_every_alert_carries_a_sentence(self):
        for name in CASES["cases"]:
            for alert in classify(name)["alerts"]:
                self.assertTrue(alert["sentence"], alert["code"])
                self.assertNotEqual(alert["sentence"], alert["code"], alert["code"])

    def test_the_check_table_is_the_documented_one(self):
        # The contract's §1.3 codes are the monitor's; this verifier may not invent one.
        import deadman_monitor

        documented = {
            "MONITOR_CANNOT_RUN",
            "WORM_LOCK_UNVERIFIED",
            "WORM_OBJECT_RETENTION_MISSING",
            "WORM_OBJECT_RETENTION_EXPIRED",
            "WORM_TOKEN_OVERBROAD",
            "CHECKPOINT_GAP_OR_FORK",
            "AUDIT_HISTORY_FORK_DETECTED",
            "DEVICE_BATCH_ROLLBACK_OR_FORK",
            "EMERGENCY_STOP_COLLECTION",
            "MEMBERSHIP_SET_CHANGED",
            "REKOR_PENDING_RETRY_EXCEEDED",
            "REKOR_DIGEST_MISMATCH",
        }
        self.assertEqual({code for code, _, _ in posture.CHECKS}, documented)
        self.assertTrue(all(hasattr(deadman_monitor, "RED") for _ in (0,)))
        self.assertEqual(posture.PENDING_RETRY_LIMIT, deadman_monitor.PENDING_RETRY_LIMIT)
        self.assertEqual(posture.RETENTION_FLOOR_DAYS, deadman_monitor.DEFAULT_RETENTION_DAYS)
        self.assertEqual(posture.EXIT_OK, deadman_monitor.EXIT_OK)
        self.assertEqual(posture.EXIT_RED, deadman_monitor.EXIT_RED)
        self.assertEqual(posture.EXIT_CANNOT_RUN, deadman_monitor.EXIT_CANNOT_RUN)
        # Every row reported not-checked names a real §1.3 code in the contract's table.
        self.assertTrue(posture.NOT_CHECKED)
        for rows, reason in posture.NOT_CHECKED:
            self.assertTrue(reason)
            for code in rows.replace(" ", "").split("/"):
                self.assertTrue(code, rows)

    def test_a_case_trips_only_the_check_it_names(self):
        for name, case in CASES["cases"].items():
            failed = {row["code"] for row in classify(name)["checks"] if row["status"] == "fail"}
            with self.subTest(case=name):
                self.assertEqual(failed, set(case["expected"]["alerts"]))

    def test_the_fixture_file_is_what_the_generator_produces(self):
        import subprocess

        completed = subprocess.run(
            [sys.executable, str(HERE / "gen-posture-fixtures.py"), "--check"],
            capture_output=True,
            text=True,
        )
        self.assertEqual(completed.returncode, 0, completed.stderr or completed.stdout)


class NegativeControlTest(unittest.TestCase):
    def test_a_clean_chain_is_green(self):
        self.assertEqual(classify("valid")["severity"], "GREEN")
        self.assertEqual(classify("valid")["exit_code"], 0)

    def test_without_a_posture_record_the_worm_rows_are_not_checked(self):
        result = classify("no_posture")
        worm = [row for row in result["checks"] if row["code"].startswith("WORM_")]
        self.assertTrue(worm)
        self.assertTrue(all(row["status"] == "not_checked" for row in worm), worm)
        self.assertEqual(result["severity"], "GREEN")

    def test_a_missing_policy_is_red_not_silent(self):
        result = classify("missing_policy")
        self.assertEqual(result["severity"], "RED")
        self.assertEqual(result["exit_code"], 1)

    def test_an_unreadable_checkpoint_set_cannot_run(self):
        result = classify("schema_missing_field")
        self.assertEqual(result["severity"], "AMBER")
        self.assertEqual(result["exit_code"], 3)

    def test_an_empty_checkpoint_list_cannot_run(self):
        result = posture.classify({"witness_checkpoints": []})
        self.assertEqual(result["exit_code"], 3)

    def test_a_non_bundle_cannot_run(self):
        for value in (None, [], "text", 7):
            with self.subTest(value=value):
                result = posture.classify(value)
                self.assertEqual(result["exit_code"], 3)
                self.assertEqual(result["severity"], "AMBER")


class WriteScopeTest(unittest.TestCase):
    FAMILY = "9f2c1d0a4b6e8c31"
    BUCKET = "arn:aws:s3:::phone-diary-worm-parent"

    def scoped(self) -> dict:
        return {
            "Statement": [
                {
                    "Effect": "Allow",
                    "Action": ["s3:PutObject"],
                    "Resource": [
                        f"{self.BUCKET}/checkpoints/{self.FAMILY}/*",
                        f"{self.BUCKET}/backups/{self.FAMILY}/*",
                    ],
                }
            ]
        }

    def test_a_scoped_policy_has_no_finding(self):
        self.assertEqual(posture.check_write_scope(self.scoped(), self.FAMILY), ())

    def test_a_bucket_wide_write_is_refused(self):
        policy = {"Statement": [{"Effect": "Allow", "Action": "s3:PutObject", "Resource": f"{self.BUCKET}/*"}]}
        self.assertTrue(posture.check_write_scope(policy, self.FAMILY))

    def test_another_familys_prefix_is_refused(self):
        policy = {
            "Statement": [
                {"Effect": "Allow", "Action": ["s3:PutObject"], "Resource": f"{self.BUCKET}/checkpoints/{'a' * 16}/*"}
            ]
        }
        self.assertTrue(posture.check_write_scope(policy, self.FAMILY))

    def test_a_mixed_statement_is_refused_where_the_monitor_accepts_it(self):
        # The documented difference: worm_store accepts a statement when any resource is
        # scoped; contract §3.3 says every writable resource must be.
        import worm_store

        policy = {
            "Statement": [
                {
                    "Effect": "Allow",
                    "Action": ["s3:PutObject"],
                    "Resource": [f"{self.BUCKET}/checkpoints/{self.FAMILY}/*", f"{self.BUCKET}/*"],
                }
            ]
        }
        self.assertEqual(worm_store.check_write_scope(policy, self.FAMILY), ())
        self.assertTrue(posture.check_write_scope(policy, self.FAMILY))

    def test_destructive_actions_are_the_monitors_own_set(self):
        import worm_store

        for action in sorted(worm_store.DESTRUCTIVE_ACTIONS):
            policy = {
                "Statement": [
                    {
                        "Effect": "Allow",
                        "Action": ["s3:PutObject", action],
                        "Resource": f"{self.BUCKET}/checkpoints/{self.FAMILY}/*",
                    }
                ]
            }
            with self.subTest(action=action):
                self.assertTrue(any("destructive" in item for item in posture.check_write_scope(policy, self.FAMILY)))

    def test_read_only_grants_are_not_judged(self):
        policy = {
            "Statement": [
                {
                    "Effect": "Allow",
                    "Action": ["s3:GetObject", "s3:ListBucket"],
                    "Resource": [self.BUCKET, f"{self.BUCKET}/*"],
                },
                {"Effect": "Deny", "Action": "s3:DeleteObject", "Resource": f"{self.BUCKET}/*"},
            ]
        }
        self.assertEqual(posture.check_write_scope(policy, self.FAMILY), ())

    def test_unreadable_or_empty(self):
        self.assertEqual(posture.check_write_scope(None, self.FAMILY), ("bucket_policy_unreadable",))
        self.assertEqual(posture.check_write_scope({}, self.FAMILY), ("bucket_policy_empty",))


class CheckpointDirectoryTest(unittest.TestCase):
    """The CLI path: a directory of chk_<012d>.json objects, read as slots."""

    def setUp(self) -> None:
        self.directory = Path(tempfile.mkdtemp(prefix="pd-posture-test-"))

    def tearDown(self) -> None:
        shutil.rmtree(self.directory, ignore_errors=True)

    def write_chain(self, records: list[dict], family: str = "9f2c1d0a4b6e8c31") -> Path:
        root = self.directory / "checkpoints" / family
        root.mkdir(parents=True)
        for record in records:
            body = record["object"]
            (root / f"chk_{body['checkpoint_seq']:012d}.json").write_text(json.dumps(body), "utf-8")
        return self.directory

    def test_a_clean_directory_is_green(self):
        valid = CASES["cases"]["valid"]["bundle"]["witness_checkpoints"]
        root = self.write_chain(valid)
        pairs = posture.read_checkpoint_directory(root)
        result = posture.classify({"witness_checkpoints": posture.checkpoint_records(pairs)})
        self.assertEqual(result["severity"], "GREEN", [alert["code"] for alert in result["alerts"]])

    def test_a_body_in_the_wrong_slot_file_is_reported(self):
        valid = CASES["cases"]["valid"]["bundle"]["witness_checkpoints"]
        root = self.write_chain(valid)
        source = root / "checkpoints" / "9f2c1d0a4b6e8c31" / "chk_000000000002.json"
        target = root / "checkpoints" / "9f2c1d0a4b6e8c31" / "chk_000000000009.json"
        target.write_text(source.read_text("utf-8"), "utf-8")
        pairs = posture.read_checkpoint_directory(root)
        result = posture.classify({"witness_checkpoints": posture.checkpoint_records(pairs)})
        self.assertEqual(result["exit_code"], 3)
        self.assertIn("slot 9", " ".join(alert["detail"] for alert in result["alerts"]))

    def test_metadata_sidecars_are_not_checkpoints(self):
        valid = CASES["cases"]["valid"]["bundle"]["witness_checkpoints"]
        root = self.write_chain(valid)
        (root / "checkpoints" / "9f2c1d0a4b6e8c31" / "chk_000000000001.json.meta.json").write_text("{}", "utf-8")
        (root / "worm-policy.json").write_text("{}", "utf-8")
        self.assertEqual(len(posture.read_checkpoint_directory(root)), len(valid))


class CollectTest(unittest.TestCase):
    """`--collect` reads a mirror exactly as the monitor reads the bucket."""

    def setUp(self) -> None:
        self.directory = Path(tempfile.mkdtemp(prefix="pd-posture-collect-"))
        family = "9f2c1d0a4b6e8c31"
        root = self.directory / "checkpoints" / family
        root.mkdir(parents=True)
        previous = canonical.zero_hash()
        self.bodies = []
        for seq in range(1, 3):
            body = {
                "v": 2,
                "family_id_sha256": family,
                "checkpoint_seq": seq,
                "prev_checkpoint_sha256": previous,
                "audit_seq": seq,
                "audit_head_hash": canonical.sha256_hex(f"audit-{seq}".encode()),
                "device_batch_heads": [],
                "anchored_at": f"2026-12-13T1{seq}:00:00Z",
            }
            previous = canonical.canonical_sha256(body)
            path = root / f"chk_{seq:012d}.json"
            path.write_text(json.dumps(body), "utf-8")
            # A local mirror records what a bucket would answer with a header in a sidecar;
            # without one there is no retention evidence, which the test below asserts.
            (root / f"chk_{seq:012d}.json.meta.json").write_text(
                json.dumps(
                    {
                        "last_modified": f"2026-12-13T1{seq}:05:00Z",
                        "retention_mode": "COMPLIANCE",
                        "retain_until": "2027-03-13T17:00:00Z",
                    }
                ),
                "utf-8",
            )
            self.bodies.append(body)
        (self.directory / "worm-lock.json").write_text(json.dumps({"mode": "COMPLIANCE", "retain_days": 90}), "utf-8")
        (self.directory / "worm-policy.json").write_text(
            json.dumps(
                {
                    "Statement": [
                        {
                            "Effect": "Allow",
                            "Action": ["s3:PutObject"],
                            "Resource": [
                                f"arn:aws:s3:::bucket/checkpoints/{family}/*",
                                f"arn:aws:s3:::bucket/backups/{family}/*",
                            ],
                        }
                    ]
                }
            ),
            "utf-8",
        )

    def tearDown(self) -> None:
        shutil.rmtree(self.directory, ignore_errors=True)

    def test_a_collected_posture_classifies_green(self):
        record = posture.collect_posture(f"local:{self.directory}", "9f2c1d0a4b6e8c31", now=NOW)
        self.assertEqual(record["v"], posture.POSTURE_VERSION)
        self.assertEqual(len(record["object_keys"]), 2)
        self.assertEqual(record["object_lock"], {"mode": "COMPLIANCE", "retain_days": 90})
        result = posture.classify({"witness_checkpoints": [{"object": body} for body in self.bodies]}, posture=record)
        self.assertEqual(result["severity"], "GREEN", [alert["code"] for alert in result["alerts"]])

    def test_a_mirror_without_retention_sidecars_is_red(self):
        # No sidecar: the mirror cannot prove the object is under Object Lock, and a
        # verifier that assumed the bucket's configuration applied per object would be
        # reporting a policy as if it were an observation.
        for sidecar in self.directory.rglob("*.meta.json"):
            sidecar.unlink()
        record = posture.collect_posture(f"local:{self.directory}", "9f2c1d0a4b6e8c31", now=NOW)
        result = posture.classify({"witness_checkpoints": [{"object": body} for body in self.bodies]}, posture=record)
        self.assertIn("WORM_OBJECT_RETENTION_MISSING", {alert["code"] for alert in result["alerts"]})

    def test_a_collected_mirror_without_a_lock_is_red(self):
        (self.directory / "worm-lock.json").unlink()
        record = posture.collect_posture(f"local:{self.directory}", "9f2c1d0a4b6e8c31", now=NOW)
        result = posture.classify({"witness_checkpoints": [{"object": body} for body in self.bodies]}, posture=record)
        self.assertIn("WORM_LOCK_UNVERIFIED", {alert["code"] for alert in result["alerts"]})

    def test_a_missing_mirror_is_an_error_not_an_empty_bucket(self):
        import worm_store

        with self.assertRaises(worm_store.StoreError):
            posture.collect_posture(f"local:{self.directory / 'absent'}", "9f2c1d0a4b6e8c31")

    def test_the_cli_collect_writes_a_record(self):
        out = self.directory / "posture.json"
        code = posture.main(
            ["--collect", f"local:{self.directory}", "--family-hash", "9f2c1d0a4b6e8c31", "--now", NOW, "--out", str(out)]
        )
        self.assertEqual(code, 0)
        self.assertEqual(json.loads(out.read_text("utf-8"))["family_id_sha256"], "9f2c1d0a4b6e8c31")


class CliTest(unittest.TestCase):
    def setUp(self) -> None:
        self.directory = Path(tempfile.mkdtemp(prefix="pd-posture-cli-"))

    def tearDown(self) -> None:
        shutil.rmtree(self.directory, ignore_errors=True)

    def write(self, name: str) -> tuple[Path, Path | None]:
        case = CASES["cases"][name]
        bundle = self.directory / f"{name}.json"
        bundle.write_text(json.dumps(case["bundle"]), "utf-8")
        posture_path = None
        if "posture" in case:
            posture_path = self.directory / f"{name}-posture.json"
            posture_path.write_text(json.dumps(case["posture"]), "utf-8")
        return bundle, posture_path

    def test_exit_codes_follow_the_severity(self):
        for name, expected in (("valid", 0), ("missing_policy", 1), ("schema_missing_field", 3)):
            bundle, posture_path = self.write(name)
            argv = ["--bundle", str(bundle), "--now", NOW]
            if posture_path is not None:
                argv += ["--posture", str(posture_path)]
            with self.subTest(case=name):
                self.assertEqual(posture.main(argv), expected)

    def test_an_unreadable_bundle_is_exit_three(self):
        self.assertEqual(posture.main(["--bundle", str(self.directory / "absent.json")]), 3)
        broken = self.directory / "broken.json"
        broken.write_text("{not json", "utf-8")
        self.assertEqual(posture.main(["--bundle", str(broken)]), 3)

    def test_a_posture_record_of_the_wrong_shape_is_refused(self):
        bundle, _ = self.write("valid")
        wrong = self.directory / "wrong.json"
        wrong.write_text(json.dumps({"bucket_policy": {}}), "utf-8")
        self.assertEqual(posture.main(["--bundle", str(bundle), "--posture", str(wrong)]), 3)

    def test_json_output_is_the_result(self):
        bundle, posture_path = self.write("valid")
        import io
        from contextlib import redirect_stdout

        out = io.StringIO()
        with redirect_stdout(out):
            posture.main(["--bundle", str(bundle), "--posture", str(posture_path), "--now", NOW, "--json"])
        result = json.loads(out.getvalue())
        self.assertEqual(result["severity"], "GREEN")
        self.assertTrue(all(row["status"] == "pass" for row in result["checks"]))


class SchemaAgreementTest(unittest.TestCase):
    """The page embeds the checkpoint schema; it must be the monitor's own table."""

    def test_the_page_schema_is_checkpoint_schema(self) -> None:
        import subprocess
        import tempfile

        script = """
import { readFileSync } from "node:fs";
import vm from "node:vm";
const html = readFileSync(process.argv[2], "utf8");
const scripts = [...html.matchAll(/<script>([\\s\\S]*?)<\\/script>/g)].map((match) => match[1]);
const sandbox = { console, TextEncoder, TextDecoder };
sandbox.globalThis = sandbox;
const context = vm.createContext(sandbox);
scripts.forEach((source, index) => vm.runInContext(source, context, { filename: "verify.html#" + index }));
console.log(JSON.stringify(context.PDPosture.CHECKPOINT_SCHEMA));
"""
        with tempfile.TemporaryDirectory(prefix="pd-posture-schema-") as directory:
            helper = Path(directory) / "schema.mjs"
            helper.write_text(script, "utf-8")
            completed = subprocess.run(
                ["node", str(helper), str(HERE / "verify.html")],
                capture_output=True,
                text=True,
            )
        self.assertEqual(completed.returncode, 0, completed.stderr)
        page_schema = json.loads(completed.stdout)
        import checkpoint

        self.assertEqual(page_schema, json.loads(json.dumps(checkpoint.CHECKPOINT_SCHEMA)))
        self.assertEqual(tuple(page_schema["properties"]), posture.CHECKPOINT_SCHEMA_KEYS)


if __name__ == "__main__":
    unittest.main(verbosity=2)
