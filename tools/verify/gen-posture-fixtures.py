#!/usr/bin/env python3
"""Build the shared posture fixtures, and refuse to let them drift.

`posture.py` (Python) and `verify_posture.js` (the page) must classify the same
checkpoint set the same way. Neither is the other's oracle: this generator writes the
cases and the expected severity/alert codes down, and each suite is asserted against
the file.

The cases are the ones that decide whether the classification can be trusted at all:

* a clean chain is GREEN, so a verifier that always fails is caught;
* each tamper trips the check it names, and *only* the checks it can trip, because a
  case that breaks two rules proves neither;
* the negative controls: a missing posture record must read `not_checked`, not
  `pass`, and a posture record with no policy must be RED, not silent.

Run:

    python3 tools/verify/gen-posture-fixtures.py            # rewrite the fixture file
    python3 tools/verify/gen-posture-fixtures.py --check    # fail if it is out of date
"""

from __future__ import annotations

import argparse
import copy
import hashlib
import json
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE.parent / "witness"))

import canonical  # noqa: E402
import posture  # noqa: E402

FIXTURES = HERE / "fixtures" / "posture-cases.json"

FAMILY = "9f2c1d0a4b6e8c31"
DEVICE_A = hashlib.sha256(b"device-a").hexdigest()
DEVICE_B = hashlib.sha256(b"device-b").hexdigest()
NOW = "2026-12-13T19:00:00Z"


def _body(seq: int, previous: str, *, audit_seq: int, heads: list, **extra) -> dict:
    body = {
        "v": 2,
        "family_id_sha256": FAMILY,
        "checkpoint_seq": seq,
        "prev_checkpoint_sha256": previous,
        "audit_seq": audit_seq,
        "audit_head_hash": hashlib.sha256(f"audit-{audit_seq}".encode()).hexdigest(),
        "device_batch_heads": heads,
        "anchored_at": f"2026-12-13T{14 + seq:02d}:00:00Z",
        "membership_set_sha256": hashlib.sha256(b"members").hexdigest(),
    }
    body.update(extra)
    return body


def build_chain() -> list[dict]:
    """Four linked checkpoints: the first points at zeroes, each links to the last."""
    head_a = {"device_id_sha256": DEVICE_A, "last_sync_seq": 3, "last_batch_sha256": hashlib.sha256(b"a3").hexdigest()}
    head_b = {"device_id_sha256": DEVICE_B, "last_sync_seq": 3, "last_batch_sha256": hashlib.sha256(b"b3").hexdigest()}
    head_a6 = {"device_id_sha256": DEVICE_A, "last_sync_seq": 6, "last_batch_sha256": hashlib.sha256(b"a6").hexdigest()}
    head_b6 = {"device_id_sha256": DEVICE_B, "last_sync_seq": 6, "last_batch_sha256": hashlib.sha256(b"b6").hexdigest()}
    plan = [[], [head_a], [head_a, head_b], [head_a6, head_b6]]
    records = []
    previous = canonical.zero_hash()
    for index, heads in enumerate(plan):
        body = _body(index + 1, previous, audit_seq=100 + index * 3, heads=heads)
        digest = canonical.canonical_sha256(body)
        records.append({"checkpoint_seq": index + 1, "checkpoint_sha256": digest, "object": body})
        previous = digest
    return records


def scoped_policy() -> dict:
    return {
        "Version": "2012-10-17",
        "Statement": [
            {
                "Sid": "ServerAppendsCheckpointsAndBackups",
                "Effect": "Allow",
                "Principal": {"AWS": "arn:aws:iam::123456789012:user/pd-witness"},
                "Action": ["s3:PutObject", "s3:AbortMultipartUpload"],
                "Resource": [
                    f"arn:aws:s3:::phone-diary-worm-parent/checkpoints/{FAMILY}/*",
                    f"arn:aws:s3:::phone-diary-worm-parent/backups/{FAMILY}/*",
                ],
            }
        ],
    }


def posture_record(**overrides) -> dict:
    record = {
        "v": 1,
        "family_id_sha256": FAMILY,
        "collected_at": NOW,
        "source": "local:fixture",
        "object_lock": {"mode": "COMPLIANCE", "retain_days": 90},
        "bucket_policy": scoped_policy(),
        "newest_object": {
            "key": f"checkpoints/{FAMILY}/chk_000000000004.json",
            "last_modified": "2026-12-13T17:00:00Z",
            "retention_mode": "COMPLIANCE",
            "retain_until": "2027-03-13T17:00:00Z",
        },
        "object_keys": [f"checkpoints/{FAMILY}/chk_00000000000{index}.json" for index in range(1, 5)],
    }
    record.update(overrides)
    return record


def _relink(records: list[dict]) -> list[dict]:
    """Recompute digests and links but keep the sequence numbers, so a gap stays a gap."""
    previous = canonical.zero_hash()
    for record in records:
        body = record["object"]
        body["prev_checkpoint_sha256"] = previous
        record["checkpoint_seq"] = body["checkpoint_seq"]
        record["checkpoint_sha256"] = canonical.canonical_sha256(body)
        previous = record["checkpoint_sha256"]
    return records


def _reseal(records: list[dict]) -> list[dict]:
    """Recompute every digest and link after a deliberate edit, so one rule is under test."""
    previous = canonical.zero_hash()
    for index, record in enumerate(records):
        body = record["object"]
        body["checkpoint_seq"] = index + 1
        body["prev_checkpoint_sha256"] = previous
        record["checkpoint_seq"] = index + 1
        record["checkpoint_sha256"] = canonical.canonical_sha256(body)
        previous = record["checkpoint_sha256"]
    return records


def cases() -> dict[str, dict]:
    chain = build_chain()
    out: dict[str, dict] = {}

    def case(name: str, records: list[dict], *, posture_record_value=..., expected_severity: str, expected_alerts: list[str], note: str):
        entry = {
            "note": note,
            "bundle": {"bundle_version": 1, "family": {"family_id_sha256": FAMILY}, "witness_checkpoints": records},
            "expected": {"severity": expected_severity, "alerts": expected_alerts},
        }
        if posture_record_value is not ...:
            entry["posture"] = posture_record_value
        out[name] = entry

    case(
        "valid",
        copy.deepcopy(chain),
        posture_record_value=posture_record(),
        expected_severity="GREEN",
        expected_alerts=[],
        note="a linked chain and a scoped, compliant bucket",
    )

    # -- the write-once slot ---------------------------------------------------
    duplicated = copy.deepcopy(chain)
    duplicated.append(copy.deepcopy(duplicated[2]))
    case(
        "duplicate_slot_copy",
        duplicated,
        posture_record_value=posture_record(),
        expected_severity="RED",
        expected_alerts=["CHECKPOINT_GAP_OR_FORK"],
        note="slot #3 stored twice, byte-identical",
    )

    rewritten = copy.deepcopy(chain)
    # A rewrite is only visible as a second object in the same slot: a single resealed
    # record is a consistent chain, which is why the anchor and the parent's floor exist.
    altered = copy.deepcopy(rewritten[2])
    altered["object"]["anchored_at"] = "2026-12-13T18:30:00Z"
    altered["checkpoint_sha256"] = canonical.canonical_sha256(altered["object"])
    rewritten.append(altered)
    case(
        "rewritten_slot",
        rewritten,
        posture_record_value=posture_record(),
        expected_severity="RED",
        expected_alerts=["CHECKPOINT_GAP_OR_FORK"],
        note="slot #3 holds two objects with different contents",
    )

    skipped = copy.deepcopy(chain)
    del skipped[1]
    _relink(skipped)
    case(
        "skipped_slot",
        skipped,
        posture_record_value=posture_record(),
        expected_severity="RED",
        expected_alerts=["CHECKPOINT_GAP_OR_FORK"],
        note="slot #2 missing",
    )

    forked = copy.deepcopy(chain)
    forked[2]["object"]["prev_checkpoint_sha256"] = hashlib.sha256(b"elsewhere").hexdigest()
    forked[2]["checkpoint_sha256"] = canonical.canonical_sha256(forked[2]["object"])
    case(
        "forked_link",
        forked,
        posture_record_value=posture_record(),
        expected_severity="RED",
        expected_alerts=["CHECKPOINT_GAP_OR_FORK"],
        note="#3 points somewhere else than #2's digest",
    )

    other_family = copy.deepcopy(chain)
    other_family[1]["object"]["family_id_sha256"] = "0" * 16
    other_family[1]["checkpoint_sha256"] = canonical.canonical_sha256(other_family[1]["object"])
    _relink(other_family)
    case(
        "another_family",
        other_family,
        posture_record_value=posture_record(),
        expected_severity="AMBER",
        expected_alerts=["MONITOR_CANNOT_RUN"],
        note="one body names another family: the monitor refuses rather than compares",
    )

    # -- the checkpoint schema ------------------------------------------------
    broken = copy.deepcopy(chain)
    del broken[1]["object"]["audit_head_hash"]
    case(
        "schema_missing_field",
        broken,
        posture_record_value=posture_record(),
        expected_severity="AMBER",
        expected_alerts=["MONITOR_CANNOT_RUN"],
        note="a body without audit_head_hash is not a checkpoint",
    )

    # -- audit ------------------------------------------------------------------
    audit = copy.deepcopy(chain)
    audit[2]["object"]["audit_seq"] = 101
    _reseal_audit = copy.deepcopy(audit)
    _reseal(_reseal_audit)
    case(
        "audit_rewritten",
        _reseal_audit,
        posture_record_value=posture_record(),
        expected_severity="RED",
        expected_alerts=["AUDIT_HISTORY_FORK_DETECTED"],
        note="audit_seq goes 103 -> 101",
    )

    # -- devices ----------------------------------------------------------------
    rollback = copy.deepcopy(chain)
    rollback[3]["object"]["device_batch_heads"] = [
        {"device_id_sha256": DEVICE_A, "last_sync_seq": 1, "last_batch_sha256": hashlib.sha256(b"a1").hexdigest()},
        {"device_id_sha256": DEVICE_B, "last_sync_seq": 6, "last_batch_sha256": hashlib.sha256(b"b6").hexdigest()},
    ]
    _reseal(rollback)
    case(
        "device_rollback",
        rollback,
        posture_record_value=posture_record(),
        expected_severity="RED",
        expected_alerts=["DEVICE_BATCH_ROLLBACK_OR_FORK"],
        note="device A reports local_seq 6 and then 1",
    )

    fork = copy.deepcopy(chain)
    fork[3]["object"]["device_batch_heads"][0]["last_sync_seq"] = 3
    fork[3]["object"]["device_batch_heads"][0]["last_batch_sha256"] = hashlib.sha256(b"other").hexdigest()
    _reseal(fork)
    case(
        "device_fork",
        fork,
        posture_record_value=posture_record(),
        expected_severity="RED",
        expected_alerts=["DEVICE_BATCH_ROLLBACK_OR_FORK"],
        note="device A holds local_seq 3 with a different batch",
    )

    emergency = copy.deepcopy(chain)
    emergency[-1]["object"]["emergency_stop_devices"] = [DEVICE_A]
    _reseal(emergency)
    case(
        "emergency_stop",
        emergency,
        posture_record_value=posture_record(),
        expected_severity="RED",
        expected_alerts=["EMERGENCY_STOP_COLLECTION"],
        note="a phone invoked the emergency stop",
    )

    membership = copy.deepcopy(chain)
    membership[-1]["object"]["membership_set_sha256"] = hashlib.sha256(b"other members").hexdigest()
    _reseal(membership)
    case(
        "membership_changed",
        membership,
        posture_record_value=posture_record(),
        expected_severity="RED",
        expected_alerts=["MEMBERSHIP_SET_CHANGED"],
        note="the family set changed between checkpoints",
    )

    # -- rekor ------------------------------------------------------------------
    # Eight consecutive unanchored checkpoints: the streak is > 6, which is the
    # monitor's limit, so seven is the first RED and eight is unambiguously past it.
    pending = copy.deepcopy(chain)
    while len(pending) < 8:
        pending.append(copy.deepcopy(pending[-1]))
    for record in pending:
        record["object"]["rekor_status"] = "pending_retry"
    _reseal(pending)
    case(
        "pending_retry_streak",
        pending,
        posture_record_value=posture_record(),
        expected_severity="RED",
        expected_alerts=["REKOR_PENDING_RETRY_EXCEEDED"],
        note="eight consecutive pending_retry checkpoints",
    )

    # -- the WORM posture --------------------------------------------------------
    case(
        "no_posture",
        copy.deepcopy(chain),
        expected_severity="GREEN",
        expected_alerts=[],
        note="without a posture record the WORM rows are not_checked, never pass",
    )

    case(
        "missing_policy",
        copy.deepcopy(chain),
        posture_record_value=posture_record(bucket_policy=None),
        expected_severity="RED",
        expected_alerts=["WORM_TOKEN_OVERBROAD"],
        note="a missing policy is not a pass (§3.4.3)",
    )

    bucket_wide = posture_record(
        bucket_policy={
            "Version": "2012-10-17",
            "Statement": [
                {
                    "Effect": "Allow",
                    "Action": ["s3:PutObject"],
                    "Resource": "arn:aws:s3:::phone-diary-worm-parent/*",
                }
            ],
        }
    )
    case(
        "bucket_wide_write",
        copy.deepcopy(chain),
        posture_record_value=bucket_wide,
        expected_severity="RED",
        expected_alerts=["WORM_TOKEN_OVERBROAD"],
        note="PutObject on the whole bucket",
    )

    mixed = copy.deepcopy(scoped_policy())
    mixed["Statement"].append(
        {
            "Effect": "Allow",
            "Action": ["s3:PutObject"],
            "Resource": [
                f"arn:aws:s3:::phone-diary-worm-parent/checkpoints/{FAMILY}/*",
                "arn:aws:s3:::phone-diary-worm-parent/*",
            ],
        }
    )
    case(
        "mixed_scoped_and_bucket_wide",
        copy.deepcopy(chain),
        posture_record_value=posture_record(bucket_policy=mixed),
        expected_severity="RED",
        expected_alerts=["WORM_TOKEN_OVERBROAD"],
        note="the monitor's any-resource rule would accept this statement; §3.3 does not",
    )

    deleting = posture_record(
        bucket_policy={
            "Version": "2012-10-17",
            "Statement": [
                {
                    "Effect": "Allow",
                    "Action": ["s3:PutObject", "s3:DeleteObject"],
                    "Resource": f"arn:aws:s3:::phone-diary-worm-parent/checkpoints/{FAMILY}/*",
                }
            ],
        }
    )
    case(
        "destructive_action",
        copy.deepcopy(chain),
        posture_record_value=deleting,
        expected_severity="RED",
        expected_alerts=["WORM_TOKEN_OVERBROAD"],
        note="the token can delete",
    )

    governance = posture_record(object_lock={"mode": "GOVERNANCE", "retain_days": 30})
    case(
        "governance_lock",
        copy.deepcopy(chain),
        posture_record_value=governance,
        expected_severity="RED",
        expected_alerts=["WORM_LOCK_UNVERIFIED"],
        note="Governance mode and a 30-day retention",
    )

    unlocked = posture_record(
        newest_object={
            "key": f"checkpoints/{FAMILY}/chk_000000000004.json",
            "last_modified": "2026-12-13T17:00:00Z",
            "retention_mode": None,
            "retain_until": "",
        }
    )
    case(
        "object_unlocked",
        copy.deepcopy(chain),
        posture_record_value=unlocked,
        expected_severity="RED",
        expected_alerts=["WORM_OBJECT_RETENTION_MISSING"],
        note="the bucket is compliant but the newest object carries no retention",
    )

    expired = posture_record(
        newest_object={
            "key": f"checkpoints/{FAMILY}/chk_000000000004.json",
            "last_modified": "2026-12-13T17:00:00Z",
            "retention_mode": "COMPLIANCE",
            "retain_until": "2026-12-01T00:00:00Z",
        }
    )
    case(
        "object_expired",
        copy.deepcopy(chain),
        posture_record_value=expired,
        expected_severity="RED",
        expected_alerts=["WORM_OBJECT_RETENTION_EXPIRED"],
        note="retention has already passed",
    )

    return out


def build_fixture_file() -> dict:
    table = cases()
    # Every case is run through the Python half before it is written down, so a case
    # whose expectation is wrong cannot be committed as the other half's oracle.
    for name, entry in table.items():
        result = posture.classify(entry["bundle"], posture=entry.get("posture"), now=NOW)
        codes = sorted({alert["code"] for alert in result["alerts"]})
        expected = entry["expected"]
        if result["severity"] != expected["severity"] or codes != sorted(expected["alerts"]):
            raise SystemExit(
                f"case {name}: classified {result['severity']} {codes}, expected {expected['severity']} {sorted(expected['alerts'])}"
            )
    return {"_comment": "Shared posture classification cases. Generated by gen-posture-fixtures.py; --check proves it matches.", "now": NOW, "cases": table}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="fail if the fixture file is stale")
    args = parser.parse_args(argv)

    rendered = json.dumps(build_fixture_file(), indent=2, sort_keys=True) + "\n"
    if args.check:
        current = FIXTURES.read_text("utf-8") if FIXTURES.is_file() else ""
        if current != rendered:
            print(f"{FIXTURES} is out of date: run python3 tools/verify/gen-posture-fixtures.py", file=sys.stderr)
            return 1
        print(f"{FIXTURES} matches the generator")
        return 0
    FIXTURES.parent.mkdir(parents=True, exist_ok=True)
    FIXTURES.write_text(rendered, "utf-8")
    print(f"wrote {FIXTURES} ({len(rendered)} bytes)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
