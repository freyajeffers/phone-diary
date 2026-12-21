#!/usr/bin/env python3
"""Build the witness-bundle fixtures, and refuse to let them drift.

`witness_bundle.py` verifies a dead-man monitoring bundle; these are the bundles it is
tested against, and every one of them is built by this file rather than edited by hand, so
the expected verdict is written down next to the bytes that produce it.

Six shapes are shipped, each as a directory *and* as a zip of the same files:

* `valid/` -- one family, four chained checkpoints, a scoped write policy, a COMPLIANCE
  Object Lock record and a parent `last_ok.json` that declares what the stream implies.
* `tampered-field/` -- `valid`, with checkpoint #3's `audit_seq` edited after it was
  chained. The body no longer matches what #4 links to, so the chain check fails; the
  edit also lowers the audit sequence, which is the monitor's `AUDIT_HISTORY_FORK_DETECTED`.
* `tampered-duplicate-slot/` -- `valid`, with checkpoint #2 rewritten in place to claim a
  different audit head. #3 still links to the original, so the chain is forked: an
  overwrite and a fork are the same event, and a WORM bucket cannot produce the first.
* `tampered-token/` -- `valid`, with the write policy granting `s3:DeleteObject` and a
  bucket-wide `PutObject`. The checkpoints are untouched: the failure is the token's.
* `red-undeclared/` -- `valid`, with an emergency stop recorded on the newest checkpoint
  while `last_ok.json` still says green. The verifier must recompute RED and refuse the
  declaration.
* `truncated/` -- `valid` without its first two checkpoints and without a heartbeat:
  nothing out of band says where the chain really starts (`truncated_chain`).
* `truncated-below-floor/` -- the same, with a heartbeat that only ever saw #1, so the
  bundle starts more than one past it (`unexplained_truncation`).

Plus `tampered-overwritten-slot.zip`, the one tamper only a zip can carry: checkpoint #2
stored twice under one name -- the honest bytes first, a rewritten body second. A reader
that keeps the last copy verifies the rewrite and never sees the overwrite.

`expectations.json` records the verdict each case must produce; `test_witness_bundle.py`
asserts them, so a fixture that stops failing the way it claims is caught by a test rather
than by a reader's memory.

Run:

    python3 tools/verify/gen-witness-fixtures.py            # rewrite fixtures/witness/
    python3 tools/verify/gen-witness-fixtures.py --check    # fail if it is out of date
"""

from __future__ import annotations

import argparse
import copy
import hashlib
import io
import json
import shutil
import sys
import warnings
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE.parent / "witness"))

import canonical  # noqa: E402
import checkpoint as checkpoint_module  # noqa: E402

OUTPUT = HERE / "fixtures" / "witness"

LAST_OK = "last_ok.json"
FAMILY = "9f2c1d0a4b6e8c31"
DEVICE_A = hashlib.sha256(b"device-a").hexdigest()
DEVICE_B = hashlib.sha256(b"device-b").hexdigest()
#: A fixed clock: a fixture whose bytes change every run is a fixture nobody reviews.
ANCHORED_AT = ["2026-12-13T15:00:00Z", "2026-12-13T16:00:00Z", "2026-12-13T17:00:00Z", "2026-12-13T18:00:00Z"]

#: What each fixture must produce, asserted by test_witness_bundle.py. The codes are the
#: contract's finding vocabulary; a fixture that stops failing the way it claims is caught
#: by the test, not by a reader's memory.
EXPECTATIONS = {
    "valid": {
        "ok": True,
        "findings": [],
        "severity": {"recomputed": "GREEN", "declared": "green", "confirmed": True},
    },
    "tampered-field": {
        "ok": False,
        "findings": ["audit_fork", "checkpoint_fork"],
        "severity": {"recomputed": "RED", "declared": "green", "confirmed": False},
    },
    "tampered-duplicate-slot": {
        "ok": False,
        "findings": ["checkpoint_fork"],
        "severity": {"recomputed": "RED", "declared": "green", "confirmed": False},
    },
    "tampered-token": {
        "ok": False,
        "findings": ["worm_token_overbroad"],
        "severity": {"recomputed": "RED", "declared": "green", "confirmed": False},
    },
    "red-undeclared": {
        # No finding code of its own: the failing check is `red-p0`, which is where the
        # contract puts the classification (the shared finding table has no entry for it).
        "ok": False,
        "findings": [],
        "severity": {"recomputed": "RED", "declared": "green", "confirmed": False},
    },
    "truncated": {
        "ok": False,
        "findings": ["last_ok_missing", "truncated_chain"],
        "severity": {"recomputed": "GREEN", "declared": "", "confirmed": False},
    },
    "truncated-below-floor": {
        "ok": False,
        "findings": ["unexplained_truncation"],
        "severity": {"recomputed": "GREEN", "declared": "green", "confirmed": True},
    },
    "tampered-overwritten-slot.zip": {
        "ok": False,
        "findings": ["checkpoint_slot_written_twice", "checkpoint_fork"],
        "severity": {"recomputed": "RED", "declared": "green", "confirmed": False},
    },
}


def _policy() -> dict:
    return {
        "Version": "2012-10-17",
        "Statement": [
            {
                "Sid": "ServerAppendsCheckpointsAndBackups",
                "Effect": "Allow",
                "Principal": {"AWS": "arn:aws:iam::123456789012:user/pd-witness"},
                "Action": ["s3:PutObject", "s3:AbortMultipartUpload"],
                "Resource": [
                    f"arn:aws:s3:::pd-witness/checkpoints/{FAMILY}/*",
                    f"arn:aws:s3:::pd-witness/backups/{FAMILY}/*",
                ],
            }
        ],
    }


def _body(sequence: int, previous: str, audit_seq: int, audit_head: str, heads: list[dict], **extra) -> dict:
    body = {
        "v": 2,
        "family_id_sha256": FAMILY,
        "checkpoint_seq": sequence,
        "prev_checkpoint_sha256": previous,
        "audit_seq": audit_seq,
        "audit_head_hash": audit_head,
        "device_chains_merkle_root": hashlib.sha256(f"merkle-{sequence}".encode()).hexdigest(),
        "device_batch_heads": heads,
        "latest_policy_sha256": hashlib.sha256(b"policy").hexdigest(),
        "rekor_status": "anchored",
        "rekor_log_index": 148291000 + sequence,
        "rekor_entry_uuid": f"fixture-uuid-{sequence}",
        "daily_counts": [{"day": "2026-12-13", "events": 3 * sequence}],
        "membership_set_sha256": hashlib.sha256(b"members").hexdigest(),
        "anchored_at": ANCHORED_AT[sequence - 1]
        if sequence <= len(ANCHORED_AT)
        else f"2026-12-13T{14 + sequence:02d}:00:00Z",
    }
    body.update(extra)
    return body


def _chain() -> list[dict]:
    """Four chained checkpoint bodies, as the server's anchorer would write them."""
    bodies: list[dict] = []
    previous = canonical.zero_hash()
    heads: list[dict] = []
    for sequence, step in ((1, 0), (2, 3), (3, 6), (4, 9)):
        if step:
            heads = [
                {
                    "device_id_sha256": DEVICE_A,
                    "last_sync_seq": step,
                    "last_batch_sha256": hashlib.sha256(b"a" + bytes([step])).hexdigest(),
                },
                {
                    "device_id_sha256": DEVICE_B,
                    "last_sync_seq": step,
                    "last_batch_sha256": hashlib.sha256(b"b" + bytes([step])).hexdigest(),
                },
            ]
        body = _body(sequence, previous, 100 + sequence * 2, hashlib.sha256(f"audit-{sequence}".encode()).hexdigest(), heads)
        bodies.append(body)
        previous = canonical.canonical_sha256(body)
    return bodies


def _last_ok(bodies: list[dict], state: str = "green") -> dict:
    newest = bodies[-1]
    return {
        "v": 1,
        "state": state,
        "checked_at": "2026-12-13T18:30:00Z",
        "latest_checkpoint_seq": newest["checkpoint_seq"],
        "latest_audit_seq": newest["audit_seq"],
        "latest_checkpoint_sha256": canonical.canonical_sha256(newest),
        "rekor_log_index": newest.get("rekor_log_index"),
        "rekor_pending_streak": 0,
        "forks": 0,
        "gaps": 0,
        "alerts": 0,
        "origin": "parent",
    }


def _lock() -> dict:
    return {"mode": "COMPLIANCE", "retain_days": 90}


def _serialise(value: object) -> bytes:
    return (json.dumps(value, indent=2, sort_keys=True) + "\n").encode()


def build_cases() -> dict[str, dict[str, bytes]]:
    """{case name: {relative path: bytes}} for every shipped fixture."""
    bodies = _chain()
    valid: dict[str, bytes] = {
        "worm-policy.json": _serialise(_policy()),
        "worm-lock.json": _serialise(_lock()),
        "last_ok.json": _serialise(_last_ok(bodies)),
    }
    for body in bodies:
        valid[f"checkpoints/{FAMILY}/chk_{body['checkpoint_seq']:012d}.json"] = _serialise(body)
    cases: dict[str, dict[str, bytes]] = {"valid": valid}

    tampered_field = dict(valid)
    edited = copy.deepcopy(bodies[2])
    edited["audit_seq"] = 1  # lower than #2's: a rewrite, not growth
    tampered_field[f"checkpoints/{FAMILY}/chk_000000000003.json"] = _serialise(edited)
    cases["tampered-field"] = tampered_field

    duplicate = dict(valid)
    rewritten = copy.deepcopy(bodies[1])
    rewritten["audit_head_hash"] = hashlib.sha256(b"rewritten").hexdigest()
    # The slot's own key, rewritten in place: a WORM bucket cannot do this, and a bundle
    # that contains it is evidence that someone did. #3 still links to the *original*
    # #2, so the chain check also fails -- which is the point: an overwrite is a fork.
    duplicate[f"checkpoints/{FAMILY}/chk_000000000002.json"] = _serialise(rewritten)
    cases["tampered-duplicate-slot"] = duplicate

    tampered_token = dict(valid)
    overbroad = _policy()
    overbroad["Statement"].append(
        {
            "Sid": "TooMuch",
            "Effect": "Allow",
            "Action": ["s3:PutObject", "s3:DeleteObject"],
            "Resource": "arn:aws:s3:::pd-witness/*",
        }
    )
    tampered_token["worm-policy.json"] = _serialise(overbroad)
    cases["tampered-token"] = tampered_token

    red_undeclared = dict(valid)
    stopping = copy.deepcopy(bodies[3])
    stopping["emergency_stop_devices"] = [DEVICE_A]
    # Re-chain #4 so the emergency stop is the only thing wrong with it.
    red_undeclared[f"checkpoints/{FAMILY}/chk_000000000004.json"] = _serialise(stopping)
    red_undeclared["last_ok.json"] = _serialise(_last_ok(bodies[:-1] + [stopping], state="green"))
    cases["red-undeclared"] = red_undeclared

    truncated = dict(valid)
    del truncated[f"checkpoints/{FAMILY}/chk_000000000001.json"]
    del truncated[f"checkpoints/{FAMILY}/chk_000000000002.json"]
    # No heartbeat: nothing out of band says where the chain really starts.
    del truncated[LAST_OK]
    cases["truncated"] = truncated

    below_floor = dict(valid)
    del below_floor[f"checkpoints/{FAMILY}/chk_000000000001.json"]
    del below_floor[f"checkpoints/{FAMILY}/chk_000000000002.json"]
    # A heartbeat that only ever saw #1: the bundle starting at #3 is not explained by it.
    below_floor[LAST_OK] = _serialise(_last_ok(bodies[:1]))
    cases["truncated-below-floor"] = below_floor
    return cases


def _zip_bytes(files: dict[str, bytes]) -> bytes:
    """The files as a zip whose members sit at the archive's root.

    A bundle is the *contents* of the directory, so the zip must not wrap them in one:
    an archive of `valid/` would have every key prefixed by `valid/` and verify as an
    empty bundle. Fixed timestamps and permissions keep the bytes reproducible.
    """
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", compression=zipfile.ZIP_STORED) as archive:
        for name in sorted(files):
            info = zipfile.ZipInfo(name, date_time=(2026, 12, 13, 18, 0, 0))
            info.external_attr = 0o100644 << 16
            archive.writestr(info, files[name])
    return buffer.getvalue()


def _zip_with_one_slot_twice(files: dict[str, bytes], name: str, second: bytes) -> bytes:
    """A zip that stores `name` twice, which is legal and which a reader must not merge."""
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", compression=zipfile.ZIP_STORED) as archive:
        for entry in sorted(files):
            info = zipfile.ZipInfo(entry, date_time=(2026, 12, 13, 18, 0, 0))
            info.external_attr = 0o100644 << 16
            archive.writestr(info, files[entry])
        info = zipfile.ZipInfo(name, date_time=(2026, 12, 13, 18, 0, 0))
        info.external_attr = 0o100644 << 16
        with warnings.catch_warnings():
            # The duplicate is the fixture: zipfile warns about it, which is exactly the
            # condition the verifier has to notice, so the warning is expected here.
            warnings.simplefilter("ignore", UserWarning)
            archive.writestr(info, second)
    return buffer.getvalue()


def render() -> dict[str, dict[str, bytes]]:
    """Every file of every fixture, directory and zip, relative to OUTPUT.

    A zip is one file, so it is a *case* in its own right (`valid.zip/` holds
    `bundle.zip`) rather than a second file inside the directory case -- otherwise the
    directory would carry an archive of itself, and a zip of that directory would nest it.
    """
    out: dict[str, dict[str, bytes]] = {}
    for name, files in build_cases().items():
        out[name] = dict(files)
        out[name + ".zip"] = {"bundle.zip": _zip_bytes(files)}
    # The one tamper only a zip can carry: the same slot under the same name, twice.
    # `tampered-duplicate-slot.zip` stores #2 twice -- the honest bytes first, the rewritten
    # body second -- so a reader that keeps the last copy verifies the rewrite unnoticed.
    valid_files = build_cases()["valid"]
    slot = f"checkpoints/{FAMILY}/chk_000000000002.json"
    rewritten = copy.deepcopy(_chain()[1])
    rewritten["audit_head_hash"] = hashlib.sha256(b"rewritten").hexdigest()
    out["tampered-overwritten-slot.zip"] = {
        "bundle.zip": _zip_with_one_slot_twice(valid_files, slot, _serialise(rewritten))
    }
    out["expectations.json"] = {
        "expectations.json": _serialise(
            {
                "_comment": (
                    "Generated by tools/verify/gen-witness-fixtures.py; --check proves it still "
                    "matches. Each case is shipped as a directory and as a zip of the same files, "
                    "and the verifier must reach the same verdict on both."
                ),
                "family_id_sha256": FAMILY,
                "cases": EXPECTATIONS,
            }
        )
    }
    return out


def _zip_members(path: Path) -> list[tuple[str, bytes]]:
    with zipfile.ZipFile(path) as archive:
        return [(info.filename, archive.read(info)) for info in archive.infolist()]


def _zip_members_bytes(payload: bytes) -> list[tuple[str, bytes]]:
    with zipfile.ZipFile(io.BytesIO(payload)) as archive:
        return [(info.filename, archive.read(info)) for info in archive.infolist()]


def _layout(wanted: dict[str, dict[str, bytes]]) -> dict[str, bytes]:
    """{path relative to OUTPUT: bytes}. A zip case is one file, not a directory of one."""
    layout: dict[str, bytes] = {}
    for group, files in wanted.items():
        if group.endswith(".zip"):
            layout[group] = files["bundle.zip"]
            continue
        if len(files) == 1 and group.endswith(".json"):
            # A single document (the expectations table) is a file, not a directory.
            (name, payload), = files.items()
            layout[name] = payload
            continue
        for name, payload in files.items():
            layout[f"{group}/{name}"] = payload
    return layout


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="fail if the shipped fixtures differ")
    args = parser.parse_args(argv)

    layout = _layout(render())
    if args.check:
        problems: list[str] = []
        for name, payload in sorted(layout.items()):
            path = OUTPUT / name
            if not path.is_file():
                problems.append(f"missing {name}")
            elif name.endswith(".zip"):
                # A zip's bytes depend on the compressor, so the fixture is compared as
                # what it is: its members, in order, with their exact contents.
                if _zip_members(path) != _zip_members_bytes(payload):
                    problems.append(f"stale {name}")
            elif path.read_bytes() != payload:
                problems.append(f"stale {name}")
        on_disk = {path.relative_to(OUTPUT).as_posix() for path in OUTPUT.rglob("*") if path.is_file()} if OUTPUT.is_dir() else set()
        for extra in sorted(on_disk - set(layout)):
            problems.append(f"unexpected {extra}")
        if problems:
            print("witness fixtures are out of date (run gen-witness-fixtures.py):", file=sys.stderr)
            for problem in problems:
                print(f"  {problem}", file=sys.stderr)
            return 1
        print(f"witness fixtures match the generator ({len(layout)} files)")
        return 0

    if OUTPUT.exists():
        shutil.rmtree(OUTPUT)
    for name, payload in sorted(layout.items()):
        path = OUTPUT / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(payload)
    print(f"wrote {len(layout)} files under {OUTPUT}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
