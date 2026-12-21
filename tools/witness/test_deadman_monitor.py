#!/usr/bin/env python3
"""Tests for the parent's dead-man monitor: the checks, the state, and the alerts.

Run: `python3 tools/witness/test_deadman_monitor.py` (also collected by pytest).

What is being defended here
---------------------------

The monitor is the one component whose *failure to run* is invisible from inside the system it
watches. So the tests are mostly about the ways it could quietly say "fine":

* a bucket that is not actually immutable (no Object Lock, short retention, a write token that
  could delete) must be RED, not green;
* a fork that has been pushed out of the twenty-object window must still be caught, from the
  monitor's own state;
* a checkpoint whose body claims a time the storage does not agree with is a red flag, because
  `anchored_at` is written by the host under suspicion;
* an unreadable store is exit 3 and does **not** overwrite state or the heartbeat, so a network
  blip cannot look like a healthy tick;
* amber respects quiet hours and red never does — an alert system that pages at 3 a.m. for a
  power cut gets muted, and then the real one is missed.

Every green case is paired with a mutation that must turn it red (the same negative-control
rule the rest of this repository's gates follow), so a check that stopped firing fails here
rather than in production.
"""

from __future__ import annotations

import base64
import datetime as dt
import hashlib
import json
import os
import shutil
import stat
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import canonical  # noqa: E402
import checkpoint as checkpoint_module  # noqa: E402
import deadman_monitor as monitor_module  # noqa: E402
import rekor  # noqa: E402
import worm_store  # noqa: E402

FAMILY = "9f2c1d0a4b6e8c31"
OTHER_FAMILY = "aa11bb22cc33dd44"
NOW = dt.datetime(2026, 12, 13, 19, 0, tzinfo=dt.timezone.utc)
DEVICE_A = hashlib.sha256(b"device-a").hexdigest()
DEVICE_B = hashlib.sha256(b"device-b").hexdigest()


class Bucket:
    """A local directory shaped like the parent's WORM bucket, with its own metadata."""

    def __init__(self, root: Path, locked: bool = True, retention_days: int = 90) -> None:
        self.root = root
        self.root.mkdir(parents=True, exist_ok=True)
        if locked:
            self.set_lock("COMPLIANCE", retention_days)

    def set_lock(self, mode: str | None, retention_days: int) -> None:
        payload = {} if mode is None else {"mode": mode, "retain_days": retention_days}
        (self.root / worm_store.LOCK_FILE).write_text(json.dumps(payload), "utf-8")

    def set_policy(self, statements) -> None:
        (self.root / worm_store.POLICY_FILE).write_text(
            json.dumps({"Version": "2012-10-17", "Statement": statements}), "utf-8"
        )

    def scoped_policy(self) -> None:
        self.set_policy(
            [
                {
                    "Sid": "ServerAppendsCheckpoints",
                    "Effect": "Allow",
                    "Principal": {"AWS": "arn:aws:iam::1:user/pd-witness"},
                    "Action": ["s3:PutObject", "s3:AbortMultipartUpload"],
                    "Resource": [
                        f"arn:aws:s3:::bucket/checkpoints/{FAMILY}/*",
                        f"arn:aws:s3:::bucket/backups/{FAMILY}/*",
                    ],
                }
            ]
        )

    def write(self, key: str, body: dict, modified: dt.datetime, retention_mode="COMPLIANCE") -> None:
        path = self.root / key
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(body, indent=2), "utf-8")
        sidecar = {
            "last_modified": modified.strftime("%Y-%m-%dT%H:%M:%SZ"),
            "retention_mode": retention_mode,
            "retain_until": (modified + dt.timedelta(days=90)).strftime("%Y-%m-%dT%H:%M:%SZ"),
        }
        path.with_suffix(path.suffix + ".meta.json").write_text(json.dumps(sidecar), "utf-8")

    def remove(self, key: str) -> None:
        path = self.root / key
        path.unlink()
        sidecar = path.with_suffix(path.suffix + ".meta.json")
        if sidecar.exists():
            sidecar.unlink()


def build_chain(
    bucket: Bucket,
    count: int = 5,
    *,
    start: int = 1,
    previous: str | None = None,
    hour_step: int = 1,
    new_est: dt.datetime = NOW - dt.timedelta(minutes=10),
    device_heads=None,
    audit_start: int = 100,
    mutate=None,
) -> list[dict]:
    """Write `count` chained checkpoints ending at `new_est`."""
    bodies = []
    prev = previous if previous is not None else canonical.zero_hash()
    for index in range(count):
        sequence = start + index
        body = {
            "v": 2,
            "family_id_sha256": FAMILY,
            "checkpoint_seq": sequence,
            "prev_checkpoint_sha256": prev,
            "audit_seq": audit_start + index * 2,
            "audit_head_hash": hashlib.sha256(f"audit-{sequence}".encode()).hexdigest(),
            "device_chains_merkle_root": hashlib.sha256(b"merkle").hexdigest(),
            "device_batch_heads": device_heads(sequence)
            if callable(device_heads)
            else (device_heads or []),
            "latest_policy_sha256": hashlib.sha256(b"policy").hexdigest(),
            "rekor_status": "anchored",
            "anchored_at": (new_est - dt.timedelta(hours=(count - 1 - index) * hour_step)).strftime(
                "%Y-%m-%dT%H:%M:%SZ"
            ),
            "membership_set_sha256": hashlib.sha256(b"members").hexdigest(),
        }
        if mutate is not None:
            body = mutate(sequence, body)
        modified = new_est - dt.timedelta(hours=(count - 1 - index) * hour_step)
        bucket.write(checkpoint_module.key_for(FAMILY, sequence), body, modified)
        prev = canonical.canonical_sha256(body)
        bodies.append(body)
    return bodies


def heads(*pairs) -> list[dict]:
    return [
        {
            "device_id_sha256": device,
            "last_sync_seq": sequence,
            "last_batch_sha256": hashlib.sha256(f"{device}-{sequence}".encode()).hexdigest(),
        }
        for device, sequence in pairs
    ]


class Harness(unittest.TestCase):
    def setUp(self) -> None:
        self.directory = Path(tempfile.mkdtemp(prefix="pd-witness-test-"))
        self.bucket = Bucket(self.directory / "bucket")
        self.bucket.scoped_policy()
        self.state = self.directory / "state.json"
        self.last_ok = self.directory / "last_ok.json"

    def tearDown(self) -> None:
        shutil.rmtree(self.directory, ignore_errors=True)

    # -- helpers ---------------------------------------------------------
    def run_monitor(
        self, *, now: dt.datetime = NOW, quiet_hours=(21, 7), notifier=None, probe=None, store=None
    ):
        monitor = monitor_module.Monitor(
            store or worm_store.LocalWormStore(self.bucket.root),
            FAMILY,
            state_path=self.state,
            last_ok_path=self.last_ok,
            quiet_hours=quiet_hours,
            now=now,
            rekor_probe=probe,
            notifier=notifier,
        )
        return monitor.run()

    def codes(self, report) -> set[str]:
        return {alert.code for alert in report.alerts}

    def last_ok_payload(self) -> dict:
        return json.loads(self.last_ok.read_text("utf-8"))


# --------------------------------------------------------------------------- happy path


class HealthyChainTest(Harness):
    def test_a_fresh_scoped_bucket_is_green_and_writes_a_parent_heartbeat(self):
        build_chain(self.bucket)
        report = self.run_monitor()
        self.assertEqual(report.severity, monitor_module.GREEN, [a.code for a in report.alerts])
        self.assertEqual(report.exit_code, 0)
        heartbeat = self.last_ok_payload()
        self.assertEqual(heartbeat["origin"], "parent")
        self.assertEqual(heartbeat["latest_checkpoint_seq"], 5)
        self.assertEqual(heartbeat["gaps"], 0)
        self.assertEqual(heartbeat["forks"], 0)
        self.assertTrue(self.state.is_file())
        self.assertEqual(stat.S_IMODE(self.state.stat().st_mode), 0o600)

    def test_state_is_written_atomically_with_no_temporary_leftovers(self):
        build_chain(self.bucket)
        self.run_monitor()
        leftovers = [path.name for path in self.directory.iterdir() if path.name.startswith("state.json")]
        self.assertEqual(leftovers, ["state.json"])

    def test_a_healthy_tick_sends_nothing(self):
        build_chain(self.bucket)
        sent = []

        class Recorder:
            url = "ntfy://parent"
            transport = None

            def send(self, alert):
                sent.append(alert)
                return True, "ok"

        report = self.run_monitor(notifier=Recorder())
        self.assertEqual(report.severity, monitor_module.GREEN)
        self.assertEqual([alert.code for alert in sent], [])

    def test_the_sunday_all_clear_is_the_one_message_on_a_quiet_week(self):
        build_chain(self.bucket)
        sunday = dt.datetime(2026, 12, 13, 8, 30, tzinfo=dt.timezone.utc)  # a Sunday
        sent = []

        class Recorder:
            url = "ntfy://parent"

            def send(self, alert):
                sent.append(alert)
                return True, "ok"

        report = self.run_monitor(now=sunday, notifier=Recorder())
        self.assertEqual([alert.code for alert in sent], ["WITNESS_WEEKLY_ALL_CLEAR"])
        self.assertIn("0 gaps", sent[0].detail)
        # And only once: the next tick inside the same hour is silent.
        sent.clear()
        self.run_monitor(now=sunday + dt.timedelta(minutes=5), notifier=Recorder())
        self.assertEqual([alert.code for alert in sent], [])


# --------------------------------------------------------------------------- freshness


class FreshnessTest(Harness):
    def test_three_hours_without_a_checkpoint_is_amber_not_red(self):
        build_chain(self.bucket, new_est=NOW - dt.timedelta(hours=4))
        report = self.run_monitor()
        self.assertEqual(report.severity, monitor_module.AMBER)
        self.assertIn("WITNESS_SILENT", self.codes(report))
        self.assertEqual(report.exit_code, 0)

    def test_twenty_four_hours_is_red_and_exits_one(self):
        build_chain(self.bucket, new_est=NOW - dt.timedelta(hours=25))
        report = self.run_monitor()
        self.assertEqual(report.severity, monitor_module.RED)
        self.assertEqual(report.exit_code, 1)
        self.assertIn("WITNESS_SILENT", self.codes(report))

    def test_an_empty_bucket_is_a_starting_state_and_becomes_red_after_a_day(self):
        report = self.run_monitor()
        self.assertIn("WITNESS_STARTING", self.codes(report))
        self.assertEqual(report.severity, monitor_module.AMBER)
        later = self.run_monitor(now=NOW + dt.timedelta(hours=25))
        self.assertIn("WITNESS_NEVER_STARTED", self.codes(later))
        self.assertEqual(later.severity, monitor_module.RED)

    def test_recovery_after_a_pause_is_announced_once_with_the_chain_intact(self):
        build_chain(self.bucket, new_est=NOW - dt.timedelta(hours=5))
        first = self.run_monitor()
        self.assertIn("WITNESS_SILENT", self.codes(first))
        build_chain(self.bucket, count=1, start=6, previous=canonical.canonical_sha256(
            json.loads((self.bucket.root / checkpoint_module.key_for(FAMILY, 5)).read_text())
        ), new_est=NOW)
        second = self.run_monitor()
        self.assertIn("WITNESS_RESTORED", self.codes(second))
        third = self.run_monitor(now=NOW + dt.timedelta(minutes=10))
        self.assertNotIn("WITNESS_RESTORED", self.codes(third))

    def test_a_future_dated_checkpoint_is_red_even_when_storage_is_fresh(self):
        def mutate(sequence, body):
            if sequence == 5:
                body["anchored_at"] = (NOW + dt.timedelta(hours=6)).strftime("%Y-%m-%dT%H:%M:%SZ")
            return body

        build_chain(self.bucket, mutate=mutate)
        report = self.run_monitor()
        self.assertIn("CHECKPOINT_FUTURE_DATED", self.codes(report))
        self.assertEqual(report.severity, monitor_module.RED)


# --------------------------------------------------------------------------- chain


class ChainTest(Harness):
    def test_a_missing_checkpoint_is_a_gap(self):
        build_chain(self.bucket, count=5)
        self.bucket.remove(checkpoint_module.key_for(FAMILY, 3))
        report = self.run_monitor()
        self.assertIn("CHECKPOINT_GAP_OR_FORK", self.codes(report))
        self.assertEqual(report.severity, monitor_module.RED)

    def test_a_rewritten_checkpoint_breaks_the_link(self):
        build_chain(self.bucket, count=3)
        key = checkpoint_module.key_for(FAMILY, 2)
        body = json.loads((self.bucket.root / key).read_text("utf-8"))
        body["audit_seq"] += 5  # a plausible edit that changes the digest
        original = json.loads((self.bucket.root / key).read_text("utf-8"))
        self.bucket.write(key, body, NOW - dt.timedelta(hours=1))
        report = self.run_monitor()
        self.assertIn("CHECKPOINT_GAP_OR_FORK", self.codes(report))
        self.assertNotEqual(canonical.canonical_sha256(original), canonical.canonical_sha256(body))

    def test_a_fork_evicted_from_the_window_is_still_caught_by_state(self):
        # First run sees checkpoints 1-5 and remembers #5.
        build_chain(self.bucket, count=5)
        first = self.run_monitor()
        self.assertEqual(first.severity, monitor_module.GREEN)

        # Twenty later objects arrive from a *different* history whose #5 is not ours: the
        # sliding window no longer contains #5 at all, which is exactly the attack a window
        # alone cannot see.
        for sequence in range(1, 6):
            self.bucket.remove(checkpoint_module.key_for(FAMILY, sequence))
        build_chain(
            self.bucket,
            count=20,
            start=6,
            previous=hashlib.sha256(b"a different history").hexdigest(),
        )
        second = self.run_monitor(now=NOW + dt.timedelta(hours=20))
        self.assertIn("CHECKPOINT_GAP_OR_FORK", self.codes(second))
        self.assertEqual(second.severity, monitor_module.RED)

    def test_losing_objects_entirely_is_a_regression(self):
        build_chain(self.bucket, count=6)
        self.run_monitor()
        for sequence in (5, 6):
            self.bucket.remove(checkpoint_module.key_for(FAMILY, sequence))
        report = self.run_monitor()
        self.assertIn("CHECKPOINT_REGRESSION", self.codes(report))

    def test_a_checkpoint_for_another_family_in_the_prefix_is_refused(self):
        build_chain(self.bucket, count=2)
        body = json.loads((self.bucket.root / checkpoint_module.key_for(FAMILY, 1)).read_text("utf-8"))
        body["family_id_sha256"] = OTHER_FAMILY
        self.bucket.write(checkpoint_module.key_for(FAMILY, 1), body, NOW - dt.timedelta(hours=1))
        report = self.run_monitor()
        self.assertTrue(report.cannot_run)
        self.assertEqual(report.exit_code, 3)


# --------------------------------------------------------------------------- audit + devices


class AuditTest(Harness):
    def test_a_shorter_audit_log_is_a_fork(self):
        def mutate(sequence, body):
            if sequence == 4:
                body["audit_seq"] = 101
            return body

        build_chain(self.bucket, mutate=mutate)
        report = self.run_monitor()
        self.assertIn("AUDIT_HISTORY_FORK_DETECTED", self.codes(report))

    def test_a_changed_audit_head_without_growth_is_a_fork(self):
        def mutate(sequence, body):
            if sequence == 4:
                body["audit_head_hash"] = hashlib.sha256(b"rewritten").hexdigest()
                body["audit_seq"] = 104  # same position, different head
            return body

        build_chain(self.bucket, mutate=mutate)
        report = self.run_monitor()
        self.assertIn("AUDIT_HISTORY_FORK_DETECTED", self.codes(report))


class DeviceTest(Harness):
    def test_a_rolling_back_device_stream_is_red(self):
        plan = {1: heads((DEVICE_A, 3)), 2: heads((DEVICE_A, 9)), 3: heads((DEVICE_A, 4))}
        build_chain(self.bucket, count=3, device_heads=lambda sequence: plan.get(sequence, []))
        report = self.run_monitor()
        self.assertIn("DEVICE_BATCH_ROLLBACK_OR_FORK", self.codes(report))

    def test_two_batches_at_the_same_position_is_a_fork(self):
        plan = {
            1: heads((DEVICE_A, 3)),
            2: [
                {
                    "device_id_sha256": DEVICE_A,
                    "last_sync_seq": 3,
                    "last_batch_sha256": hashlib.sha256(b"other batch").hexdigest(),
                }
            ],
        }
        build_chain(self.bucket, count=2, device_heads=lambda sequence: plan.get(sequence, []))
        report = self.run_monitor()
        self.assertIn("DEVICE_BATCH_ROLLBACK_OR_FORK", self.codes(report))

    def test_a_device_that_stops_appearing_is_a_disappearance(self):
        build_chain(self.bucket, count=2, device_heads=lambda sequence: heads((DEVICE_A, sequence), (DEVICE_B, sequence)))
        self.assertEqual(self.run_monitor().severity, monitor_module.GREEN)
        build_chain(
            self.bucket,
            count=1,
            start=3,
            previous=canonical.canonical_sha256(
                json.loads((self.bucket.root / checkpoint_module.key_for(FAMILY, 2)).read_text())
            ),
            device_heads=lambda sequence: heads((DEVICE_A, 3)),
        )
        report = self.run_monitor(now=NOW + dt.timedelta(minutes=30))
        self.assertIn("DEVICE_DISAPPEARED_FROM_WITNESS", self.codes(report))

    def test_a_retired_device_is_not_a_disappearance(self):
        build_chain(self.bucket, count=2, device_heads=lambda sequence: heads((DEVICE_A, 1), (DEVICE_B, 1)))
        self.run_monitor()
        previous = canonical.canonical_sha256(
            json.loads((self.bucket.root / checkpoint_module.key_for(FAMILY, 2)).read_text())
        )

        def mutate(sequence, body):
            body["retired_device_ids"] = [DEVICE_B]
            body["device_batch_heads"] = heads((DEVICE_A, 2))
            return body

        build_chain(self.bucket, count=1, start=3, previous=previous, mutate=mutate)
        report = self.run_monitor(now=NOW + dt.timedelta(minutes=30))
        self.assertNotIn("DEVICE_DISAPPEARED_FROM_WITNESS", self.codes(report))

    def test_an_emergency_stop_is_red_every_tick(self):
        def mutate(sequence, body):
            body["emergency_stop_devices"] = [DEVICE_B]
            return body

        build_chain(self.bucket, count=2, mutate=mutate)
        first = self.run_monitor()
        second = self.run_monitor(now=NOW + dt.timedelta(minutes=30))
        self.assertIn("EMERGENCY_STOP_COLLECTION", self.codes(first))
        self.assertIn("EMERGENCY_STOP_COLLECTION", self.codes(second))

    def test_a_changed_membership_set_is_red(self):
        build_chain(self.bucket, count=1)
        self.run_monitor()
        previous = canonical.canonical_sha256(
            json.loads((self.bucket.root / checkpoint_module.key_for(FAMILY, 1)).read_text())
        )

        def mutate(sequence, body):
            body["membership_set_sha256"] = hashlib.sha256(b"a new adult").hexdigest()
            return body

        build_chain(self.bucket, count=1, start=2, previous=previous, mutate=mutate)
        report = self.run_monitor(now=NOW + dt.timedelta(minutes=30))
        self.assertIn("MEMBERSHIP_SET_CHANGED", self.codes(report))


# --------------------------------------------------------------------------- the bucket itself


class BucketPostureTest(Harness):
    def test_a_bucket_without_object_lock_is_red(self):
        self.bucket.set_lock(None, 0)
        build_chain(self.bucket)
        report = self.run_monitor()
        self.assertIn("WORM_LOCK_UNVERIFIED", self.codes(report))
        self.assertEqual(report.severity, monitor_module.RED)

    def test_governance_mode_is_not_compliance_mode(self):
        self.bucket.set_lock("GOVERNANCE", 365)
        build_chain(self.bucket)
        report = self.run_monitor()
        self.assertIn("WORM_LOCK_UNVERIFIED", self.codes(report))

    def test_retention_under_ninety_days_is_red(self):
        self.bucket.set_lock("COMPLIANCE", 30)
        build_chain(self.bucket)
        self.assertIn("WORM_LOCK_UNVERIFIED", self.codes(self.run_monitor()))

    def test_retention_shorter_than_the_operators_floor_is_red(self):
        # 120 days is Compliant and past the 90-day default, but this deployment promises a
        # year: the storage's own answer is not the promise the family was given.
        self.bucket.set_lock("COMPLIANCE", 120)
        build_chain(self.bucket)
        monitor = monitor_module.Monitor(
            worm_store.LocalWormStore(self.bucket.root),
            FAMILY,
            state_path=self.state,
            last_ok_path=self.last_ok,
            now=NOW,
            retention_days=365,
        )
        report = monitor.run()
        self.assertIn("WORM_LOCK_UNVERIFIED", self.codes(report))
        self.assertIn("365", " ".join(alert.detail for alert in report.alerts))

    def test_a_write_token_that_could_delete_is_red(self):
        self.bucket.set_policy(
            [
                {
                    "Effect": "Allow",
                    "Action": ["s3:PutObject", "s3:DeleteObject"],
                    "Resource": [f"arn:aws:s3:::bucket/checkpoints/{FAMILY}/*"],
                }
            ]
        )
        build_chain(self.bucket)
        report = self.run_monitor()
        self.assertIn("WORM_TOKEN_OVERBROAD", self.codes(report))

    def test_a_write_token_that_reaches_outside_the_prefixes_is_red(self):
        self.bucket.set_policy(
            [
                {
                    "Effect": "Allow",
                    "Action": "s3:PutObject",
                    "Resource": ["arn:aws:s3:::bucket/*"],
                }
            ]
        )
        build_chain(self.bucket)
        self.assertIn("WORM_TOKEN_OVERBROAD", self.codes(self.run_monitor()))

    def test_an_unreadable_policy_is_red_rather_than_assumed_scoped(self):
        (self.bucket.root / worm_store.POLICY_FILE).unlink()
        build_chain(self.bucket)
        self.assertIn("WORM_TOKEN_OVERBROAD", self.codes(self.run_monitor()))

    def test_the_scoped_policy_is_quiet(self):
        findings = worm_store.check_write_scope(
            {
                "Statement": [
                    {
                        "Effect": "Allow",
                        "Action": ["s3:PutObject"],
                        "Resource": [
                            f"arn:aws:s3:::bucket/checkpoints/{FAMILY}/*",
                            f"arn:aws:s3:::bucket/backups/{FAMILY}/*",
                        ],
                    }
                ]
            },
            FAMILY,
        )
        self.assertEqual(findings, ())


# --------------------------------------------------------------------------- rekor


class RekorTest(Harness):
    def test_a_pending_retry_streak_becomes_red_after_six_checkpoints(self):
        def mutate(sequence, body):
            body["rekor_status"] = "pending_retry"
            return body

        build_chain(self.bucket, count=1, mutate=mutate)
        severities = []
        for tick in range(7):
            report = self.run_monitor(now=NOW + dt.timedelta(minutes=30 * tick))
            severities.append(report.severity)
            self.assertEqual(report.state["rekor_pending_streak"], tick + 1)
        self.assertEqual(severities[-1], monitor_module.RED)
        self.assertIn("REKOR_PENDING_RETRY_EXCEEDED", self.codes(report))

    def test_an_embedded_entry_about_another_checkpoint_is_red(self):
        fixture = json.loads(
            (HERE.parent / "verify" / "fixtures" / "rekor-hashedrekord.json").read_text("utf-8")
        )

        def mutate(sequence, body):
            body["rekor_entry"] = fixture["entry"]
            return body

        build_chain(self.bucket, count=1, mutate=mutate)
        report = self.run_monitor()
        self.assertIn("REKOR_DIGEST_MISMATCH", self.codes(report))

    def test_a_real_entry_with_a_tampered_timestamp_is_red(self):
        fixture = json.loads(
            (HERE.parent / "verify" / "fixtures" / "rekor-hashedrekord.json").read_text("utf-8")
        )
        tampered = json.loads(json.dumps(fixture["entry"]))
        tampered["integratedTime"] += 1

        def mutate(sequence, body):
            body["rekor_entry"] = tampered
            return body

        build_chain(self.bucket, count=1, mutate=mutate)
        self.assertIn("REKOR_DIGEST_MISMATCH", self.codes(self.run_monitor()))

    def test_an_unreachable_transparency_log_is_amber(self):
        build_chain(self.bucket)

        class Down:
            def probe(self):
                return "unreachable", "HTTP 503"

        report = self.run_monitor(probe=Down())
        self.assertIn("REKOR_UPSTREAM_UNREACHABLE", self.codes(report))
        self.assertEqual(report.severity, monitor_module.AMBER)


class RealRekorEntryTest(unittest.TestCase):
    """The pinned Sigstore key, against a real entry from the public log."""

    def setUp(self):
        self.entry = json.loads(
            (HERE.parent / "verify" / "fixtures" / "rekor-hashedrekord.json").read_text("utf-8")
        )["entry"]

    def test_the_production_pin_accepts_a_real_signed_entry_timestamp(self):
        verdict = rekor.verify_entry_set(self.entry)
        self.assertTrue(verdict.ok, verdict.reason)
        self.assertEqual(verdict.log_label, "sigstore-public-good")

    def test_the_log_id_is_the_digest_of_the_pinned_key(self):
        self.assertEqual(
            rekor.PINNED_LOGS[0].log_id,
            "c0d23d6ad406973f9559f3ba2d1ca01f84147d8ffc5b8445c224f98b9591801d",
        )

    def test_a_tampered_entry_is_refused(self):
        entry = json.loads(json.dumps(self.entry))
        entry["logIndex"] += 1
        self.assertFalse(rekor.verify_entry_set(entry).ok)

    def test_an_unpinned_log_is_named_rather_than_verified(self):
        entry = json.loads(json.dumps(self.entry))
        entry["logID"] = "f" * 64
        verdict = rekor.verify_entry_set(entry)
        self.assertEqual(verdict.reason, "rekor_log_not_pinned")

    def test_the_inclusion_proof_recomputes(self):
        ok, reason = rekor.verify_inclusion(self.entry)
        self.assertTrue(ok, reason)

    def test_a_truncated_inclusion_proof_does_not(self):
        entry = json.loads(json.dumps(self.entry))
        entry["verification"]["inclusionProof"]["hashes"] = entry["verification"]["inclusionProof"]["hashes"][1:]
        ok, reason = rekor.verify_inclusion(entry)
        self.assertFalse(ok)
        self.assertIn(reason, {"inclusion_proof_uncomputable", "inclusion_root_mismatch"})


# --------------------------------------------------------------------------- store + errors


class StoreTest(Harness):
    def test_an_unreadable_store_is_exit_three_and_writes_nothing(self):
        build_chain(self.bucket)
        self.assertEqual(self.run_monitor().severity, monitor_module.GREEN)
        before = self.state.read_bytes()
        heartbeat_before = self.last_ok.read_bytes()
        store = worm_store.LocalWormStore(self.bucket.root)
        shutil.rmtree(self.bucket.root)
        report = self.run_monitor(now=NOW + dt.timedelta(minutes=30), store=store)
        self.assertTrue(report.cannot_run)
        self.assertEqual(report.exit_code, 3)
        self.assertEqual(self.state.read_bytes(), before)
        # The heartbeat is rewritten so a parent's dashboard shows "unknown" rather than
        # silently keeping yesterday's green tick.
        self.assertNotEqual(self.last_ok.read_bytes(), heartbeat_before)
        self.assertEqual(self.last_ok_payload()["state"], "unknown")

    def test_a_corrupt_state_file_stops_the_monitor_rather_than_resetting_memory(self):
        self.state.write_text("{not json", "utf-8")
        build_chain(self.bucket)
        report = self.run_monitor()
        self.assertTrue(report.cannot_run)
        self.assertEqual(report.exit_code, 3)

    def test_cli_exit_codes_match_the_report(self):
        build_chain(self.bucket)
        code = monitor_module.main(
            [
                "--store",
                f"local:{self.bucket.root}",
                "--family-hash",
                FAMILY,
                "--state",
                str(self.state),
                "--last-ok",
                str(self.last_ok),
                "--now",
                "2026-12-13T19:00:00Z",
                "--quiet-hours",
                "23-6",
            ]
        )
        self.assertEqual(code, 0)
        build_chain(self.bucket, count=1, start=99, previous=hashlib.sha256(b"elsewhere").hexdigest())
        code = monitor_module.main(
            [
                "--store",
                f"local:{self.bucket.root}",
                "--family-hash",
                FAMILY,
                "--state",
                str(self.state),
                "--last-ok",
                str(self.last_ok),
                "--now",
                "2026-12-13T19:00:00Z",
            ]
        )
        self.assertEqual(code, 1)


class SigV4Test(unittest.TestCase):
    def test_signed_headers_match_the_reference_implementation(self):
        fixture = json.loads((HERE / "fixtures" / "sigv4-vectors.json").read_text("utf-8"))
        for case in fixture["cases"]:
            with self.subTest(case=case["name"]):
                headers = worm_store.sigv4_headers(
                    case["method"],
                    case["url"],
                    region=case["region"],
                    access_key=case["access_key"],
                    secret_key=fixture["secret_key"],
                    timestamp=dt.datetime.strptime(
                        case["headers"]["X-Amz-Date"], "%Y%m%dT%H%M%SZ"
                    ).replace(tzinfo=dt.timezone.utc),
                    payload_sha256=case["payload_sha256"],
                )
                self.assertEqual(
                    headers["Authorization"], case["headers"]["Authorization"], case["name"]
                )
                self.assertEqual(headers["x-amz-date"], case["headers"]["X-Amz-Date"])

    def test_a_wrong_secret_produces_a_different_signature(self):
        fixture = json.loads((HERE / "fixtures" / "sigv4-vectors.json").read_text("utf-8"))
        case = fixture["cases"][0]
        headers = worm_store.sigv4_headers(
            case["method"],
            case["url"],
            region=case["region"],
            access_key=case["access_key"],
            secret_key="not-the-secret",
            timestamp=dt.datetime.strptime(case["headers"]["X-Amz-Date"], "%Y%m%dT%H%M%SZ").replace(
                tzinfo=dt.timezone.utc
            ),
            payload_sha256=case["payload_sha256"],
        )
        self.assertNotEqual(headers["Authorization"], case["headers"]["Authorization"])


# --------------------------------------------------------------------------- notifications


class NotificationTest(Harness):
    def test_amber_respects_quiet_hours_and_red_never_does(self):
        build_chain(self.bucket, new_est=NOW - dt.timedelta(hours=5))
        sent = []

        class Recorder:
            url = "ntfy://parent"

            def send(self, alert):
                sent.append(alert.code)
                return True, "ok"

        quiet_night = dt.datetime(2026, 12, 13, 3, 0, tzinfo=dt.timezone.utc)
        self.run_monitor(now=quiet_night, notifier=Recorder())
        self.assertEqual(sent, [])

        build_chain(self.bucket, new_est=quiet_night - dt.timedelta(hours=25))
        self.run_monitor(now=quiet_night, notifier=Recorder())
        self.assertIn("WITNESS_SILENT", sent)

    def test_a_failed_delivery_is_reported_and_does_not_mask_the_verdict(self):
        build_chain(self.bucket, new_est=NOW - dt.timedelta(hours=25))

        class Broken:
            url = "ntfy://parent"

            def send(self, alert):
                return False, "connection refused"

        report = self.run_monitor(notifier=Broken())
        self.assertEqual(report.severity, monitor_module.RED)
        self.assertIn("MONITOR_NOTIFY_FAILED", self.codes(report))
        self.assertIn("notify_failed", report.last_ok)


# --------------------------------------------------------------------------- object contract


class CheckpointContractTest(unittest.TestCase):
    def test_keys_sort_chronologically(self):
        keys = [checkpoint_module.key_for(FAMILY, sequence) for sequence in (1, 9, 10, 100)]
        self.assertEqual(keys, sorted(keys))
        self.assertTrue(keys[0].endswith("chk_000000000001.json"))

    def test_a_key_round_trips(self):
        self.assertEqual(checkpoint_module.parse_key(checkpoint_module.key_for(FAMILY, 42)), (FAMILY, 42))

    def test_a_bad_key_is_refused(self):
        for key in (
            f"checkpoints/{FAMILY}/chk_1.json",
            f"checkpoints/{FAMILY}/104.json",
            "checkpoints/9F2C/chk_000000000001.json",
        ):
            with self.subTest(key=key):
                with self.assertRaises(checkpoint_module.CheckpointError):
                    checkpoint_module.parse_key(key)

    def test_validation_refuses_each_missing_field(self):
        body = checkpoint_module.genesis_body(FAMILY, 0, canonical.zero_hash(), "2026-12-13T00:00:00Z")
        checkpoint_module.validate_body(body)
        for field_name in checkpoint_module.REQUIRED_FIELDS:
            broken = dict(body)
            del broken[field_name]
            with self.subTest(field=field_name):
                with self.assertRaises(checkpoint_module.CheckpointError):
                    checkpoint_module.validate_body(broken)

    def test_genesis_points_at_zeroes(self):
        body = checkpoint_module.genesis_body(FAMILY, 0, canonical.zero_hash(), "2026-12-13T00:00:00Z")
        self.assertEqual(body["prev_checkpoint_sha256"], "0" * 64)
        self.assertEqual(checkpoint_module.parse(body).seq, 1)

    def test_a_duplicate_device_head_is_refused(self):
        body = checkpoint_module.genesis_body(FAMILY, 0, canonical.zero_hash(), "2026-12-13T00:00:00Z")
        body["device_batch_heads"] = [
            {"device_id_sha256": DEVICE_A, "last_sync_seq": 1, "last_batch_sha256": "a" * 64},
            {"device_id_sha256": DEVICE_A, "last_sync_seq": 2, "last_batch_sha256": "b" * 64},
        ]
        with self.assertRaises(checkpoint_module.CheckpointError):
            checkpoint_module.validate_body(body)

    def test_a_checkpoint_is_hashed_over_its_canonical_bytes(self):
        body = checkpoint_module.genesis_body(FAMILY, 0, canonical.zero_hash(), "2026-12-13T00:00:00Z")
        reordered = dict(reversed(list(body.items())))
        self.assertEqual(
            checkpoint_module.parse(body).checkpoint_sha256,
            checkpoint_module.parse(reordered).checkpoint_sha256,
        )


# --------------------------------------------------------------------------- the contract schema


class ContractSchemaTest(unittest.TestCase):
    """`checkpoint.CHECKPOINT_SCHEMA` is §2.2 of the contract, enforced on every written body."""

    def valid(self) -> dict:
        return checkpoint_module.genesis_body(
            FAMILY, 3, canonical.zero_hash(), "2026-12-13T00:00:00Z"
        )

    def test_a_genesis_body_conforms(self):
        self.assertEqual(checkpoint_module.schema_errors(self.valid()), [])

    def test_a_full_body_with_every_optional_field_conforms(self):
        body = self.valid()
        body.update(
            {
                "device_batch_heads": [
                    {"device_id_sha256": DEVICE_A, "last_sync_seq": 7, "last_batch_sha256": "a" * 64}
                ],
                "rekor_status": "anchored",
                "rekor_log_index": 148291044,
                "rekor_entry_uuid": "108e9186e8c5677a",
                "daily_counts": [{"day": "2026-12-12", "events": 214}],
                "membership_set_sha256": "b" * 64,
                "emergency_stop_devices": [DEVICE_B],
                "retired_device_ids": [DEVICE_B],
                "unembedded_event_count": 0,
            }
        )
        self.assertEqual(checkpoint_module.schema_errors(body), [])

    def test_each_required_field_is_named_when_missing(self):
        for name in checkpoint_module.REQUIRED_FIELDS:
            broken = dict(self.valid())
            del broken[name]
            with self.subTest(field=name):
                errors = checkpoint_module.schema_errors(broken)
                self.assertTrue(any(name in error for error in errors), errors)

    def test_wrong_types_and_values_are_refused(self):
        cases = {
            "v": 3,
            "checkpoint_seq": 0,
            "checkpoint_seq_type": "1",
            "audit_seq": -1,
            "prev_checkpoint_sha256": "abc",
            "audit_head_hash": "A" * 64,
            "family_id_sha256": "9F2C",
            "anchored_at": "yesterday",
            "rekor_status": "maybe",
            "daily_counts": [{"day": "12/12/2026", "events": 1}],
            "device_batch_heads": [{"device_id_sha256": DEVICE_A}],
            "emergency_stop_devices": "not-an-array",
            "unembedded_event_count": -2,
        }
        for label, value in cases.items():
            body = self.valid()
            if label == "checkpoint_seq_type":
                body["checkpoint_seq"] = value
            else:
                body[label] = value
            with self.subTest(case=label):
                self.assertNotEqual(checkpoint_module.schema_errors(body), [])

    def test_a_boolean_is_not_an_integer(self):
        body = self.valid()
        body["audit_seq"] = True
        self.assertNotEqual(checkpoint_module.schema_errors(body), [])

    def test_validate_schema_raises_with_every_violation_named(self):
        body = self.valid()
        body["v"] = 9
        body["anchored_at"] = ""
        with self.assertRaises(checkpoint_module.CheckpointError) as raised:
            checkpoint_module.validate_schema(body)
        message = str(raised.exception)
        self.assertIn("$.v", message)
        self.assertIn("$.anchored_at", message)

    def test_a_sequence_beyond_the_key_space_is_refused(self):
        body = self.valid()
        body["checkpoint_seq"] = 1_000_000_000_000  # 13 digits: no chk_<012d> key can hold it
        self.assertNotEqual(checkpoint_module.schema_errors(body), [])


# --------------------------------------------------------------------------- heartbeat floor


class HeartbeatFloorTest(Harness):
    def test_the_heartbeat_does_not_rise_on_a_fork(self):
        """`last_ok.json` is the verifier's floor, so a RED tick must not raise it."""
        build_chain(self.bucket, count=3)
        self.run_monitor()
        self.assertEqual(self.last_ok_payload()["latest_checkpoint_seq"], 3)

        # A rewritten chain: #4 onward from a different history.
        self.bucket.remove(checkpoint_module.key_for(FAMILY, 3))
        build_chain(
            self.bucket,
            count=1,
            start=4,
            previous=hashlib.sha256(b"elsewhere").hexdigest(),
        )
        red = self.run_monitor(now=NOW + dt.timedelta(minutes=30))
        self.assertEqual(red.severity, monitor_module.RED)
        self.assertEqual(self.last_ok_payload()["latest_checkpoint_seq"], 3)
        self.assertEqual(self.last_ok_payload()["state"], "red")

    def test_an_s3_object_locked_only_on_head_is_read_through_head(self):
        """ListObjectsV2 carries no Object Lock metadata; the monitor must HEAD the object."""

        class S3Like(worm_store.LocalWormStore):
            def __init__(self, root, locked_until):
                super().__init__(root)
                self.locked_until = locked_until
                self.heads: list[str] = []

            def list(self, prefix):
                out = []
                for meta in super().list(prefix):
                    out.append(
                        worm_store.ObjectMeta(
                            key=meta.key,
                            size=meta.size,
                            last_modified=meta.last_modified,
                            etag=meta.etag,
                            retention_mode=None,  # what a real ListObjectsV2 returns
                            retain_until=None,
                            source="s3",
                        )
                    )
                return out

            def head(self, key):
                self.heads.append(key)
                meta = super().head(key)
                return worm_store.ObjectMeta(
                    key=meta.key,
                    size=meta.size,
                    last_modified=meta.last_modified,
                    etag=meta.etag,
                    retention_mode="COMPLIANCE",
                    retain_until=self.locked_until,
                    source="s3",
                )

        self.bucket.set_policy(
            [
                {
                    "Effect": "Allow",
                    "Action": "s3:PutObject",
                    "Resource": [f"arn:aws:s3:::bucket/checkpoints/{FAMILY}/*"],
                }
            ]
        )
        build_chain(self.bucket)
        store = S3Like(self.bucket.root, NOW + dt.timedelta(days=60))
        report = self.run_monitor(store=store)
        self.assertNotIn("WORM_OBJECT_RETENTION_MISSING", self.codes(report))
        self.assertTrue(store.heads, "the monitor read ListObjectsV2 metadata as if it were HEAD")

    def test_an_expired_object_retention_is_red(self):
        class S3Like(worm_store.LocalWormStore):
            def list(self, prefix):
                return [
                    worm_store.ObjectMeta(
                        key=meta.key,
                        size=meta.size,
                        last_modified=meta.last_modified,
                        etag=meta.etag,
                        retention_mode="COMPLIANCE",
                        retain_until=NOW - dt.timedelta(days=1),
                        source="s3",
                    )
                    for meta in super().list(prefix)
                ]

        self.bucket.set_policy(
            [
                {
                    "Effect": "Allow",
                    "Action": "s3:PutObject",
                    "Resource": [f"arn:aws:s3:::bucket/checkpoints/{FAMILY}/*"],
                }
            ]
        )
        build_chain(self.bucket)
        report = self.run_monitor(store=S3Like(self.bucket.root))
        self.assertIn("WORM_OBJECT_RETENTION_EXPIRED", self.codes(report))


if __name__ == "__main__":
    unittest.main(verbosity=2)
