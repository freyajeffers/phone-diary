#!/usr/bin/env python3
"""Build the shared verification fixtures, and refuse to let them drift.

Two implementations verify a bundle: `tools/verify/bundle.py` (for a parent's terminal and
for the court sheet) and `tools/verify/verify_core.js` (for `verify.html`, which runs with no
install at all). They are separate code on purpose — one should be able to catch a mistake in
the other — and they are held together by this file: the same bundles, the same expected
finding codes, asserted by `test_verify_bundle.py` and `test_verify_html.mjs`.

The bundles are synthetic, and the reason is not laziness. A genuine Sigstore entry names one
artifact digest, so it can anchor exactly one checkpoint; a fixture chain of four checkpoints
needs four entries, which means signing them. So the fixture log is a **test key** whose
public half is embedded in the fixture file: `tools/verify/gen-fixtures.py` signs the entries
with a fixed key and fixed nonces, so the file is reproducible byte for byte. The *real*
Sigstore key is exercised separately, against a real entry, in
`fixtures/rekor-hashedrekord.json` — a fixture that would prove nothing about chaining and
everything about whether SET verification works at all.

Run:

    python3 tools/verify/gen-fixtures.py            # rewrite fixtures/bundles.json
    python3 tools/verify/gen-fixtures.py --check    # fail if it is out of date
"""

from __future__ import annotations

import argparse
import base64
import copy
import hashlib
import json
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE.parent / "witness"))

import bundle as bundle_module  # noqa: E402
import datetime as _dt
import canonical  # noqa: E402
import ecdsa_p256  # noqa: E402

FIXTURES = HERE / "fixtures" / "bundles.json"
OUTPUT = HERE / "fixtures" / "bundles.json"  # one name, so a rename cannot half-apply

# A fixed key and fixed nonces: fixtures must be reproducible, and a random signature would
# make every regeneration a diff nobody can read.
TEST_SECRET = 0x5F2C1D0A4B6E8C31A2B3C4D5E6F70011223344556677889900AABBCCDDEEFF1
NONCES = [0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88, 0x99]

FAMILY = "9f2c1d0a4b6e8c31"
DEVICE_A = hashlib.sha256(b"device-a").hexdigest()
DEVICE_B = hashlib.sha256(b"device-b").hexdigest()
#: The old row of phone B, merged into it (a re-enrolment leaves two rows for one phone).
DEVICE_C = hashlib.sha256(b"device-c").hexdigest()
#: The device list carries salted digests, and the merge record names raw device ids.
#: The map is deliberately NOT the identity: a verifier that compared the two without
#: translating would pass only while the two spellings happened to coincide.
DEVICE_B_RAW = "d1000000-0000-4000-8000-0000000000b1"
DEVICE_C_RAW = "d1000000-0000-4000-8000-0000000000c1"
MERGE_ID = "e6000000-0000-4000-8000-0000000000a1"
EXPORTED_AT = "2026-12-13T18:00:00Z"
NOW = "2026-12-13T19:00:00Z"


def _epoch(day: int, hour: int) -> int:
    return int(_dt.datetime(2026, 12, day, hour, 0, tzinfo=_dt.timezone.utc).timestamp())
ANCHOR_BASE_INDEX = 5000


# --------------------------------------------------------------------------- DER + signing


def _der(tag: int, content: bytes) -> bytes:
    length = len(content)
    if length < 0x80:
        header = bytes([tag, length])
    else:
        encoded = length.to_bytes((length.bit_length() + 7) // 8, "big")
        header = bytes([tag, 0x80 | len(encoded)]) + encoded
    return header + content


def _der_integer(value: int) -> bytes:
    raw = value.to_bytes((value.bit_length() + 8) // 8 or 1, "big")
    return _der(0x02, raw)


def _public_point(secret: int) -> tuple[int, int]:
    point = ecdsa_p256._point_mul(secret, (ecdsa_p256.GX, ecdsa_p256.GY))
    if point is None:  # pragma: no cover - a secret of 0 would do this
        raise SystemExit("test secret produces the point at infinity")
    return point


def _spki_der(secret: int) -> bytes:
    x, y = _public_point(secret)
    point = b"\x04" + x.to_bytes(32, "big") + y.to_bytes(32, "big")
    algorithm = _der(0x30, _der(0x06, ecdsa_p256.OID_EC_PUBLIC_KEY) + _der(0x06, ecdsa_p256.OID_PRIME256V1))
    return _der(0x30, algorithm + _der(0x03, b"\x00" + point))


def _pem(der: bytes) -> str:
    body = base64.b64encode(der).decode("ascii")
    lines = [body[index : index + 64] for index in range(0, len(body), 64)]
    return "-----BEGIN PUBLIC KEY-----\n" + "\n".join(lines) + "\n-----END PUBLIC KEY-----\n"


def _sign(message: bytes, secret: int, nonce: int) -> bytes:
    point = ecdsa_p256._point_mul(nonce, (ecdsa_p256.GX, ecdsa_p256.GY))
    if point is None:  # pragma: no cover
        raise SystemExit("nonce produces the point at infinity")
    r = point[0] % ecdsa_p256.N
    digest = int.from_bytes(hashlib.sha256(message).digest(), "big")
    s = pow(nonce, -1, ecdsa_p256.N) * (digest + r * secret) % ecdsa_p256.N
    if s == 0:  # pragma: no cover
        raise SystemExit("degenerate signature")
    low_s = min(s, ecdsa_p256.N - s)
    return _der(0x30, _der_integer(r) + _der_integer(low_s))


LOG_PEM = _pem(_spki_der(TEST_SECRET))
LOG_ID = hashlib.sha256(_spki_der(TEST_SECRET)).hexdigest()


def _fixture_log():
    return rekor_module().PinnedLog("fixture-log", LOG_PEM)


def rekor_module():
    import rekor

    return rekor


def make_entry(digest: str, log_index: int, integrated_time: int, nonce: int) -> dict:
    """A real hashedrekord entry body, signed by the fixture log key."""
    rekor = rekor_module()
    body = {
        "apiVersion": "0.0.1",
        "kind": "hashedrekord",
        "spec": {
            "data": {"hash": {"algorithm": "sha256", "value": digest}},
            "signature": {
                "content": base64.b64encode(b"fixture-signature").decode("ascii"),
                "publicKey": {"content": base64.b64encode(LOG_PEM.encode("ascii")).decode("ascii")},
            },
        },
    }
    body_b64 = base64.b64encode(
        json.dumps(body, sort_keys=True, separators=(",", ":")).encode("utf-8")
    ).decode("ascii")
    entry = {"body": body_b64, "integratedTime": integrated_time, "logID": LOG_ID, "logIndex": log_index}
    payload = rekor.set_payload(entry)
    signature = _sign(payload, TEST_SECRET, nonce)
    entry["verification"] = {"signedEntryTimestamp": base64.b64encode(signature).decode("ascii")}
    return entry


# --------------------------------------------------------------------------- the bundle


def merge_record_sha256(
    survivor: str,
    absorbed: str,
    seq_offset: int,
    absorbed_events: int,
    duplicate_events: int,
    checkpoint_seq: int,
    duplicate_event_ids: list[str],
) -> str:
    """The server's merge-record digest, exactly as bundle.py recomputes it."""
    ids = ",".join(sorted(str(value) for value in duplicate_event_ids))
    text = (
        "pd_merge_record_v1|"
        f"{survivor}|{absorbed}|{seq_offset}|{absorbed_events}|"
        f"{duplicate_events}|{checkpoint_seq}|{ids}"
    )
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def _iso_day(offset_days: int) -> str:
    return f"2026-12-{13 - offset_days:02d}"


def build_valid() -> dict:
    events: list[dict] = []
    proofs: list[dict] = []
    device_state: dict[str, int] = {DEVICE_A: 0, DEVICE_B: 0}
    rows_digests: dict[str, str] = {}

    for device_index, device in enumerate((DEVICE_A, DEVICE_B)):
        for batch in range(2):
            start = device_state[device] + 1
            rows = []
            for step in range(3):
                local_seq = start + step
                rows.append(
                    {
                        "sync_proof_id": f"proof-{device_index}-{batch}",
                        "local_seq": local_seq,
                        "device_id_sha256": device,
                        "event_type": "app_usage" if step % 2 == 0 else "notification",
                        "observed_at": f"{_iso_day(2 - batch)}T0{8 + step}:00:00Z",
                        "clock_state": "trusted",
                        "evicted": False,
                        "payload": {
                            "package": f"com.example.app{step}",
                            "minutes": 5 + step,
                            "latitude": -119.1234567 if step == 0 else None,
                            "precision": "coarse",
                        },
                    }
                )
            device_state[device] = start + 2
            proofs.append(
                {
                    "proof_id": f"proof-{device_index}-{batch}",
                    "device_id_sha256": device,
                    "batch_sha256": hashlib.sha256(f"{device}-{batch}".encode()).hexdigest(),
                    "rows_sha256": canonical.canonical_sha256(rows),
                    "local_seq_from": start,
                    "local_seq_to": start + 2,
                    "event_count": len(rows),
                    "received_at": f"{_iso_day(2 - batch)}T12:00:00Z",
                }
            )
            rows_digests[f"proof-{device_index}-{batch}"] = canonical.canonical_sha256(rows)
            events.extend(rows)

    daily: dict[str, int] = {}
    for event in events:
        day = event["observed_at"][:10]
        daily[day] = daily.get(day, 0) + 1
    daily_counts = [{"day": day, "events": count} for day, count in sorted(daily.items())]

    def head(device: str, seq: int) -> dict:
        # The witnessed value is the digest of the stored rows, which is what the verifier
        # recomputes; the device's own `batch_sha256` is carried beside it as opaque evidence.
        for proof in proofs:
            if proof["device_id_sha256"] == device and proof["local_seq_to"] == seq:
                return {
                    "device_id_sha256": device,
                    "last_sync_seq": seq,
                    "last_batch_sha256": rows_digests[proof["proof_id"]],
                }
        raise SystemExit(f"no proof for {device} at {seq}")

    head_plan = [
        [],
        [head(DEVICE_A, 3)],
        [head(DEVICE_A, 3), head(DEVICE_B, 3)],
        [head(DEVICE_A, 6), head(DEVICE_B, 6)],
    ]

    checkpoints = []
    previous_digest = canonical.zero_hash()
    for index, heads in enumerate(head_plan):
        body = {
            "v": 2,
            "family_id_sha256": FAMILY,
            "checkpoint_seq": index + 1,
            "prev_checkpoint_sha256": previous_digest,
            "audit_seq": 100 + index * 3,
            "audit_head_hash": hashlib.sha256(f"audit-{index}".encode()).hexdigest(),
            "device_chains_merkle_root": hashlib.sha256(f"merkle-{index}".encode()).hexdigest(),
            "device_batch_heads": heads,
            "latest_policy_sha256": hashlib.sha256(f"policy-{index}".encode()).hexdigest(),
            "rekor_status": "anchored",
            "anchored_at": f"2026-12-13T{14 + index:02d}:00:00Z",
            "daily_counts": daily_counts,
            "membership_set_sha256": hashlib.sha256(b"members").hexdigest(),
        }
        digest = canonical.canonical_sha256(body)
        checkpoints.append({"checkpoint_seq": index + 1, "checkpoint_sha256": digest, "object": body})
        previous_digest = digest

    anchors = [
        {
            "checkpoint_seq": 3,
            "entry": make_entry(checkpoints[2]["checkpoint_sha256"], ANCHOR_BASE_INDEX, _epoch(13, 17), NONCES[0]),
        },
        {
            "checkpoint_seq": 4,
            "entry": make_entry(checkpoints[3]["checkpoint_sha256"], ANCHOR_BASE_INDEX + 1, _epoch(13, 18), NONCES[1]),
        },
    ]

    return {
        "bundle_version": 1,
        "exported_at": EXPORTED_AT,
        "family": {"family_id_sha256": FAMILY, "label": "Fixture family"},
        "devices": [
            {"device_id_sha256": DEVICE_A, "label": "phone A", "enrolled_at": "2026-11-01T00:00:00Z"},
            {"device_id_sha256": DEVICE_B, "label": "phone B", "enrolled_at": "2026-11-02T00:00:00Z"},
            # phone B was re-enrolled: this old row is a tombstone merged into B.
            {"device_id_sha256": DEVICE_C, "label": "phone B (old row)",
             "enrolled_at": "2026-10-20T00:00:00Z",
             "tombstone_kind": "merged", "merged_into_device_id": DEVICE_B},
        ],
        "merge_records": [
            {"id": MERGE_ID,
             "survivor_device_id": DEVICE_B_RAW, "absorbed_device_id": DEVICE_C_RAW,
             "survivor_seq_min": 1, "survivor_seq_max": 6,
             "absorbed_seq_min": 1, "absorbed_seq_max": 4,
             "seq_offset": 6, "overlapping": True,
             "absorbed_events": 3, "duplicate_events": 1,
             "duplicate_event_ids": ["6b0e0d2a-0000-4000-8000-000000000001"],
             "checkpoint_seq": 4,
             "merged_at": "2026-12-13T13:30:00.000000Z",
             "record_sha256": merge_record_sha256(
                 DEVICE_B_RAW, DEVICE_C_RAW, 6, 3, 1, 4, ["6b0e0d2a-0000-4000-8000-000000000001"])},
        ],
        # The export's map from a raw device id (what a merge record names) to the salted
        # digest the device list carries. A verifier cannot compare the two otherwise.
        "merge_device_aliases": {DEVICE_B_RAW: DEVICE_B, DEVICE_C_RAW: DEVICE_C},
        "witness_checkpoints": checkpoints,
        "device_sync_proofs": proofs,
        "events": events,
        "rekor_anchors": anchors,
        "attestation": {
            "apk_signer_sha256": hashlib.sha256(b"apk-signer").hexdigest(),
            "google_roots": ["android-key-attestation-2022-rsa", "key-attestation-ca1-2025-ec"],
        },
        # A summary exists in real exports and is never evidence. Every number the cover
        # sheet prints is recomputed from rows, and `summary_lie` below proves it.
        "summary": {"events": len(events), "checkpoints": len(checkpoints), "devices": 2},
    }


def _reseal(bundle: dict, fork_at: int | None = None) -> dict:
    """Recompute every digest and re-sign every anchor after a deliberate edit.

    A fixture that breaks two rules at once proves neither: the second finding hides whether
    the first one actually fired. So after an edit the chain is repaired *except* for the one
    link under test (`fork_at`), anchors are re-signed against the new digests, and each case
    can then name exactly the findings it expects.
    """
    previous = None
    for record in bundle["witness_checkpoints"]:
        body = record["object"]
        if previous is not None and body.get("checkpoint_seq") != fork_at:
            body["prev_checkpoint_sha256"] = previous
        record["checkpoint_seq"] = body["checkpoint_seq"]
        record["checkpoint_sha256"] = canonical.canonical_sha256(body)
        previous = record["checkpoint_sha256"]
    digests = {record["checkpoint_seq"]: record["checkpoint_sha256"] for record in bundle["witness_checkpoints"]}
    for index, anchor in enumerate(bundle.get("rekor_anchors") or []):
        target = digests.get(anchor["checkpoint_seq"])
        if target is None:
            continue
        old = anchor["entry"]
        anchor["entry"] = make_entry(target, old["logIndex"], old["integratedTime"], NONCES[index % len(NONCES)])
    return bundle


def variants(valid: dict) -> dict[str, tuple[dict, list[str], dict]]:
    """(bundle, expected finding codes, verifier options) for each case."""
    cases: dict[str, tuple[dict, list[str], dict]] = {}
    cases["valid"] = (valid, [], {})

    # A merge record whose numbers were edited after the fact: its digest no longer
    # recomputes, which is exactly what an offline reader can check.
    merge_edited = copy.deepcopy(valid)
    merge_edited["merge_records"][0]["seq_offset"] += 1
    cases["merge_record_tampered"] = (merge_edited, ["merge_record_tampered"], {})

    # A merge that names nothing: the absorbed device stopped pointing at its survivor.
    merge_dangling = copy.deepcopy(valid)
    merge_dangling["devices"][2]["merged_into_device_id"] = DEVICE_A
    cases["merge_alias_dangling"] = (merge_dangling, ["merge_alias_dangling"], {})

    dropped = copy.deepcopy(valid)
    target = next(proof for proof in dropped["device_sync_proofs"] if proof["proof_id"] == "proof-0-1")
    rows = [row for row in dropped["events"] if row["sync_proof_id"] == "proof-0-1"]
    dropped["events"].remove(rows[1])
    cases["dropped_row"] = (
        dropped,
        [
            "proof_row_count_mismatch",
            "proof_rows_mismatch",
            "local_seq_gap",
            "batch_head_mismatch",
            "daily_count_mismatch",
        ],
        {},
    )
    _ = target

    edited = copy.deepcopy(valid)
    for row in edited["events"]:
        if row["sync_proof_id"] == "proof-1-0" and row["local_seq"] == 2:
            row["payload"]["minutes"] = 99
    cases["edited_row"] = (edited, ["proof_rows_mismatch"], {})

    forked = copy.deepcopy(valid)
    forked["witness_checkpoints"][1]["object"]["prev_checkpoint_sha256"] = hashlib.sha256(b"elsewhere").hexdigest()
    _reseal(forked, fork_at=2)
    cases["forked_checkpoint"] = (forked, ["checkpoint_fork"], {})

    gapped = copy.deepcopy(valid)
    del gapped["witness_checkpoints"][1]
    _reseal(gapped)
    cases["checkpoint_gap"] = (gapped, ["checkpoint_gap"], {})

    truncated = copy.deepcopy(valid)
    del truncated["witness_checkpoints"][0]
    del truncated["witness_checkpoints"][0]
    truncated["rekor_anchors"] = [anchor for anchor in truncated["rekor_anchors"] if anchor["checkpoint_seq"] == 4]
    cases["truncated_no_floor"] = (truncated, ["truncated_chain"], {})
    cases["truncated_with_floor"] = (copy.deepcopy(truncated), [], {"min_checkpoint_seq": 2})

    audited = copy.deepcopy(valid)
    audited["witness_checkpoints"][2]["object"]["audit_seq"] = 101
    _reseal(audited)
    cases["rewritten_audit"] = (audited, ["audit_fork"], {})

    rolled_back = copy.deepcopy(valid)
    # A device that reported local_seq 6 and then 3: the stream went backwards. Both heads
    # carry the digest of a real proof, so the rollback is the only thing wrong with it.
    digest_at = {
        proof["local_seq_to"]: proof["rows_sha256"]
        for proof in rolled_back["device_sync_proofs"]
        if proof["device_id_sha256"] == DEVICE_A
    }
    plan = {3: 6, 4: 3}
    for record in rolled_back["witness_checkpoints"]:
        seq = record["object"]["checkpoint_seq"]
        if seq not in plan:
            continue
        for head in record["object"]["device_batch_heads"]:
            if head["device_id_sha256"] == DEVICE_A:
                head["last_sync_seq"] = plan[seq]
                head["last_batch_sha256"] = digest_at[plan[seq]]
    _reseal(rolled_back)
    cases["device_rollback"] = (rolled_back, ["device_rollback"], {})

    bad_set = copy.deepcopy(valid)
    bad_set["rekor_anchors"][0]["entry"]["integratedTime"] += 60
    cases["bad_rekor_set"] = (bad_set, ["rekor_set_invalid"], {})

    swapped = copy.deepcopy(valid)
    swapped["rekor_anchors"][1]["entry"] = make_entry(
        hashlib.sha256(b"another checkpoint").hexdigest(), ANCHOR_BASE_INDEX + 1, _epoch(13, 18), NONCES[2]
    )
    cases["rekor_digest_swap"] = (swapped, ["rekor_digest_mismatch"], {})

    unanchored = copy.deepcopy(valid)
    unanchored["rekor_anchors"] = []
    cases["unanchored"] = (unanchored, ["unanchored_bundle"], {})

    empty_checkpoints = copy.deepcopy(valid)
    empty_checkpoints["witness_checkpoints"] = []
    empty_checkpoints["rekor_anchors"] = []
    cases["empty_checkpoints"] = (empty_checkpoints, ["empty_witness_checkpoints"], {})

    empty_devices = copy.deepcopy(valid)
    empty_devices["devices"] = []
    # The merge record still names two devices, so it is also unresolvable: deleting the
    # device list must not turn the merge check into a silent pass.
    cases["empty_devices"] = (empty_devices, ["empty_devices", "merge_device_unknown"], {})

    summary_lie = copy.deepcopy(valid)
    summary_lie["summary"] = {"events": 999999, "checkpoints": 99, "devices": 7, "note": "ignore me"}
    cases["summary_lie"] = (summary_lie, [], {})

    wrong_version = copy.deepcopy(valid)
    wrong_version["bundle_version"] = 2
    cases["wrong_version"] = (wrong_version, ["bundle_version_unsupported"], {})

    cases["stale"] = (copy.deepcopy(valid), ["stale_bundle"], {"now_offset_hours": 12})

    moved_row = copy.deepcopy(valid)
    for row in moved_row["events"]:
        if row["sync_proof_id"] == "proof-1-0" and row["local_seq"] == 1:
            row["device_id_sha256"] = DEVICE_A
    cases["row_device_mismatch"] = (moved_row, ["row_device_mismatch", "proof_rows_mismatch"], {})

    return cases


def build_fixture_file() -> dict:
    valid = build_valid()
    # The fixture bundles are anchored by the fixture log key, so the self-check has to pin
    # that key rather than Sigstore's. The real key is exercised in test_verify_bundle.py.
    result = bundle_module.verify_bundle(
        valid,
        now=_dt.datetime(2026, 12, 13, 19, 0, tzinfo=_dt.timezone.utc),
        min_checkpoint_seq=None,
        logs=(_fixture_log(),),
    )
    if not result.ok:
        raise SystemExit(f"the 'valid' fixture does not verify: {[f.code for f in result.findings]}")
    cases = variants(valid)
    return {
        "_comment": (
            "Shared verification fixtures. Generated by tools/verify/gen-fixtures.py; run it "
            "with --check to prove this file still matches the generator. The log key is a "
            "test key, not Sigstore's: a real entry can anchor exactly one artifact digest, so "
            "a four-checkpoint chain cannot be built from real entries. Real Sigstore data is "
            "in rekor-hashedrekord.json."
        ),
        "log": {"label": "fixture-log", "pem": LOG_PEM, "log_id": LOG_ID},
        "now": NOW,
        "bundles": {name: case[0] for name, case in cases.items()},
        "expectations": {name: case[1] for name, case in cases.items()},
        "options": {name: case[2] for name, case in cases.items()},
        # The Python verifier's derived numbers, so the JavaScript verifier has something to
        # be wrong against. Both are checked against these; neither is checked against itself.
        "derived": _derived_for_cases(cases),
        # The sentence each finding code prints, taken from the Python table. The JavaScript
        # table is checked against it, so "undefined" cannot appear on the page for a code one
        # half knows and the other forgot.
        "sentences": dict(sorted(bundle_module.SENTENCES.items())),
    }


def _derived_for_cases(cases: dict) -> dict:
    base_now = _dt.datetime(2026, 12, 13, 19, 0, tzinfo=_dt.timezone.utc)
    logs = (_fixture_log(),)
    out = {}
    for name, (payload, _expected, options) in cases.items():
        now = base_now + _dt.timedelta(hours=options.get("now_offset_hours", 0))
        result = bundle_module.verify_bundle(
            payload, now=now, min_checkpoint_seq=options.get("min_checkpoint_seq"), logs=logs
        )
        out[name] = result.derived.as_dict()
    return out


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="fail if the fixture file is stale")
    args = parser.parse_args(argv)

    rendered = json.dumps(build_fixture_file(), indent=2, sort_keys=True) + "\n"
    if args.check:
        current = OUTPUT.read_text("utf-8") if OUTPUT.is_file() else ""
        if current != rendered:
            print(f"{OUTPUT} is out of date: run python3 tools/verify/gen-fixtures.py", file=sys.stderr)
            return 1
        print(f"{OUTPUT} matches the generator")
        return 0
    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    OUTPUT.write_text(rendered, "utf-8")
    print(f"wrote {OUTPUT} ({len(rendered)} bytes)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
