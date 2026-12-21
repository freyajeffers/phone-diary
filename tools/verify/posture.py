#!/usr/bin/env python3
"""Recompute the W12-02E monitor's RED P0 classification offline, from a bundle.

The parent's dead-man monitor (`tools/witness/deadman_monitor.py`) decides RED from
things only it can see: the storage's own `LastModified`, per-object Object Lock
headers, the live bucket policy and the parent-owned `state.json`. An exported
`verify-bundle.json` carries the checkpoint bodies and the family digest, and nothing
else of that evidence. So this module decides the rows of the contract's §1.3 table
that a bundle can decide, reports every other row as NOT CHECKED with the reason, and
derives the same severity vocabulary the monitor uses:

    RED         any RED alert                    -> exit 1
    AMBER       only AMBER alerts                -> exit 0
    cannot-run  a body that is not a checkpoint   -> exit 3
    GREEN       no alerts                        -> exit 0

The bucket facts come from the parent, never from the watched host
---------------------------------------------------------------

`--posture` is a small JSON record the parent produces from **her own** bucket
(`aws s3api get-bucket-policy`, `get-object-lock-configuration`, `head-object`), the
same way `--last-ok` supplies the verifier's floor. It is deliberately not a section
of the bundle: a policy the exporter writes is a policy the exporter is judged
against, and `R9-WO-03` already says parent-origin evidence must live outside the
server-writable document. `--collect` builds the record from a store the parent can
read (`local:<dir>` or `s3:<endpoint>|<bucket>|<region>` with read-only credentials).

When no posture is supplied the WORM rows are reported `not_checked` and the verdict
says so; when one is supplied but carries no policy, that is
`bucket_policy_unreadable` and RED, because contract §3.4.3 is explicit that a
missing policy is not a pass.

Two more rules, stated so they are not hidden:

* **A checkpoint that is not a checkpoint stops the classification.** The monitor
  refuses rather than compare a malformed body (§1.2.6); so does this, with
  `MONITOR_CANNOT_RUN`, and the severity is never reported GREEN.
* **The slot is the sequence.** A checkpoint key has no timestamp (`R10-10`), so a
  repeated `checkpoint_seq` is either an identical copy or a rewrite of a slot that
  is supposed to be write-once, and both are reported.

This is the Python half of the rule set the page runs (`verify_posture.js`).
`tools/verify/fixtures/posture-cases.json` carries the expected classification for
every case, and both halves are asserted against it.

Usage
-----

    python3 tools/verify/posture.py --bundle verify-bundle.json [--posture posture.json]
    python3 tools/verify/posture.py --checkpoints checkpoints/ [--posture posture.json]
    python3 tools/verify/posture.py --collect local:/srv/worm-mirror --family-hash 9f2c1d0a4b6e8c31 --out posture.json

Exit codes: `0` GREEN or AMBER, `1` RED, `3` the input could not be read or the
classification could not run.
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import re
import sys
from pathlib import Path

_HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(_HERE.parent / "witness"))

import checkpoint as checkpoint_module  # noqa: E402
import rekor  # noqa: E402
import worm_store  # noqa: E402

GREEN = "GREEN"
AMBER = "AMBER"
RED = "RED"

EXIT_OK = 0
EXIT_RED = 1
EXIT_CANNOT_RUN = 3

#: Rows of the contract's §1.3 table this verifier can decide, in the order they are
#: reported. The code and severity are the monitor's own vocabulary: the same alert
#: means the same thing in a terminal, on the page and on a printed sheet, and no new
#: code is invented here.
CHECKS = (
    (
        "MONITOR_CANNOT_RUN",
        AMBER,
        "a checkpoint body fails the §2.2 schema or names another family, so nothing after it was compared",
    ),
    (
        "WORM_LOCK_UNVERIFIED",
        RED,
        "the bucket's Object Lock is absent, GOVERNANCE, or shorter than 90 days",
    ),
    (
        "WORM_OBJECT_RETENTION_MISSING",
        RED,
        "the newest object carries no COMPLIANCE retention metadata",
    ),
    (
        "WORM_OBJECT_RETENTION_EXPIRED",
        RED,
        "the newest object's retain_until is in the past",
    ),
    (
        "WORM_TOKEN_OVERBROAD",
        RED,
        "the bucket policy is missing, empty, grants a destructive action, or writes outside the family's two prefixes",
    ),
    (
        "CHECKPOINT_GAP_OR_FORK",
        RED,
        "a checkpoint slot is skipped, repeated, rewritten, or does not link to the one before it",
    ),
    (
        "AUDIT_HISTORY_FORK_DETECTED",
        RED,
        "audit_seq decreased between checkpoints, or held while audit_head_hash changed",
    ),
    (
        "DEVICE_BATCH_ROLLBACK_OR_FORK",
        RED,
        "a device's last_sync_seq went backwards, or held with a different last_batch_sha256",
    ),
    (
        "EMERGENCY_STOP_COLLECTION",
        RED,
        "the newest checkpoint's emergency_stop_devices is non-empty",
    ),
    (
        "MEMBERSHIP_SET_CHANGED",
        RED,
        "membership_set_sha256 changed between two checkpoints",
    ),
    (
        "REKOR_PENDING_RETRY_EXCEEDED",
        RED,
        "more than 6 consecutive checkpoints carry rekor_status pending_retry",
    ),
    (
        "REKOR_DIGEST_MISMATCH",
        RED,
        "an embedded rekor_entry fails its SET, or attests a digest other than its checkpoint's",
    ),
)

#: §1.3 rows a bundle cannot decide, and why. Reported beside the checks so a reader
#: sees what a PASS does not cover instead of assuming the monitor's whole table ran.
NOT_CHECKED = (
    ("WITNESS_STARTING", "it ages an empty window against first_run_at, which lives in the parent's state"),
    ("WITNESS_NEVER_STARTED", "it ages an empty window against first_run_at, which lives in the parent's state"),
    ("WITNESS_SILENT", "it ages objects against the storage's LastModified, which a bundle does not carry"),
    ("WITNESS_RESTORED", "it compares freshness stages held in the parent's state"),
    ("CHECKPOINT_FUTURE_DATED", "it compares anchored_at with the storage timestamp"),
    ("CHECKPOINT_REGRESSION", "it compares the newest seq with state.json, which lives in the parent's account"),
    (
        "DEVICE_DISAPPEARED_FROM_WITNESS",
        "it needs the monitor's active_device_ids history and the newest retired_device_ids",
    ),
    ("REKOR_UPSTREAM_UNREACHABLE", "the offline verifier makes no network request by construction"),
    ("MONITOR_NOTIFY_FAILED", "there is no delivery sink here"),
    ("WITNESS_WEEKLY_ALL_CLEAR", "there is no schedule here"),
)

#: The sentence each alert prints. Rendered with textContent, never as markup.
SENTENCES = {
    "MONITOR_CANNOT_RUN": "A checkpoint in this bundle is not a checkpoint, so the classification stopped there.",
    "WORM_LOCK_UNVERIFIED": "The bucket does not prove it is immutable.",
    "WORM_OBJECT_RETENTION_MISSING": "The newest checkpoint is not held under Object Lock.",
    "WORM_OBJECT_RETENTION_EXPIRED": "The newest checkpoint's retention window has already passed.",
    "WORM_TOKEN_OVERBROAD": "The server's bucket token can do more than append to its own prefixes.",
    "CHECKPOINT_GAP_OR_FORK": "The checkpoint chain is not a single unbroken sequence.",
    "AUDIT_HISTORY_FORK_DETECTED": "The audit log history was rewritten or truncated between checkpoints.",
    "DEVICE_BATCH_ROLLBACK_OR_FORK": "A device's stream went backwards or forked.",
    "EMERGENCY_STOP_COLLECTION": "A phone invoked the emergency stop; collection is halted until a parent resumes it.",
    "MEMBERSHIP_SET_CHANGED": "The set of people in this family changed between checkpoints.",
    "REKOR_PENDING_RETRY_EXCEEDED": "Checkpoints have not been anchored in the public log for too long.",
    "REKOR_DIGEST_MISMATCH": "An embedded transparency-log entry does not verify or names another checkpoint.",
}

#: Consecutive pending-retry checkpoints before the monitor goes RED (§1.3 #17).
PENDING_RETRY_LIMIT = 6

#: The Object Lock floor the monitor enforces (§1.3 #1).
RETENTION_FLOOR_DAYS = 90

#: The posture record this verifier knows how to read.
POSTURE_VERSION = 1

#: The checkpoint schema the page embeds (`verify_posture.js`). It cannot be imported
#: there (the monitor's tree is standard-library Python and the page has no build step
#: that could carry it across), so the two are compared here by `test_posture.py`.
CHECKPOINT_SCHEMA_KEYS = tuple(checkpoint_module.CHECKPOINT_SCHEMA["properties"])

#: What a checkpoint object file is called inside a checkpoint directory.
OBJECT_NAME = re.compile(r"^chk_(\d{12,})\.json$")


def _alert(code: str, severity: str, detail: str = "") -> dict:
    return {"code": code, "severity": severity, "sentence": SENTENCES.get(code, code), "detail": detail}


def _check_row(code: str, severity: str, status: str, detail: str = "") -> dict:
    return {"code": code, "severity": severity, "status": status, "detail": detail}


def _as_list(value: object) -> list:
    if isinstance(value, dict):
        return [value]
    return value if isinstance(value, list) else []


def _instant(value: object) -> dt.datetime | None:
    if not isinstance(value, str) or not value:
        return None
    try:
        return dt.datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return None


def _within_prefix(resource: object, prefix: str) -> bool:
    """True only when `resource` addresses files under `prefix` and nothing beside them.

    Mirrors `tools/witness/worm_store.py::_within_prefix`: the bucket name is not
    compared (the policy names its own bucket), only the key tail.
    """
    if not isinstance(resource, str):
        return False
    head, separator, tail = resource.partition("/")
    if not separator or not head.startswith("arn:aws:s3:::"):
        return False
    return tail.startswith(prefix)


def check_write_scope(policy: object, family_hash: str) -> tuple[str, ...]:
    """Findings against the write-token rule: empty means the policy is scoped.

    The mirror of `worm_store.check_write_scope`, with one deliberate difference
    recorded rather than hidden: that function accepts a statement when *any* one of
    its resources is inside a permitted prefix, so a statement granting `PutObject`
    on both `checkpoints/<family>/*` and the whole bucket passes it. This verifier
    refuses every writable resource outside both prefixes, which is what contract
    §3.3 says a scoped token is. A statement mixing a scoped and an unscoped resource
    is REF here and accepted by the monitor: that is a monitor defect, not a
    disagreement about the rule.
    """
    if not isinstance(policy, dict):
        return ("bucket_policy_unreadable",)
    statements = _as_list(policy.get("Statement"))
    if not statements:
        return ("bucket_policy_empty",)
    prefixes = (f"checkpoints/{family_hash}/", f"backups/{family_hash}/")
    findings: list[str] = []
    for index, statement in enumerate(statements):
        if not isinstance(statement, dict) or statement.get("Effect") != "Allow":
            continue
        actions = statement.get("Action")
        if isinstance(actions, str):
            actions = [actions]
        if not isinstance(actions, list):
            continue
        writable = [str(action) for action in actions if "PutObject" in str(action) or str(action) == "*"]
        destructive = sorted({str(action) for action in actions if str(action) in worm_store.DESTRUCTIVE_ACTIONS})
        if destructive:
            findings.append(f"statement_{index}_destructive:{','.join(destructive)}")
        if not writable:
            continue
        resources = statement.get("Resource")
        if isinstance(resources, str):
            resources = [resources]
        if not isinstance(resources, list) or not resources:
            findings.append(f"statement_{index}_no_resource")
            continue
        outside = [
            str(resource) for resource in resources if not any(_within_prefix(resource, prefix) for prefix in prefixes)
        ]
        if outside:
            findings.append(f"statement_{index}_outside_scoped_prefixes:{','.join(outside)}")
    return tuple(findings)


def load_posture(path: str | Path) -> dict:
    """Read the parent-supplied posture record, refusing a document we cannot trust."""
    raw = json.loads(Path(path).expanduser().read_text("utf-8"))
    if not isinstance(raw, dict) or raw.get("v") != POSTURE_VERSION:
        raise ValueError(f"{path}: a posture record is an object with v = {POSTURE_VERSION}")
    return raw


def collect_posture(store_spec: str, family_hash: str, *, now: str = "") -> dict:
    """Build a posture record from a store the parent can read.

    Reads exactly what the monitor reads: the bucket's Object Lock configuration,
    its policy, the object listing and the newest object's retention headers. The
    store is opened with `worm_store.open_store`, so `local:` needs nothing and
    `s3:` needs the parent's read-only credentials in the environment.
    """
    store = worm_store.open_store(store_spec)
    prefix = f"checkpoints/{family_hash}/"
    metas = sorted(store.list(prefix), key=lambda meta: meta.key)
    posture = store.lock_posture()
    newest = metas[-1] if metas else None
    newest_meta = None
    if newest is not None:
        fetched = store.head(newest.key)
        newest_meta = {
            "key": fetched.key,
            "last_modified": fetched.last_modified.isoformat().replace("+00:00", "Z") if fetched.last_modified else "",
            "retention_mode": fetched.retention_mode,
            "retain_until": fetched.retain_until.isoformat().replace("+00:00", "Z") if fetched.retain_until else "",
        }
    return {
        "v": POSTURE_VERSION,
        "family_id_sha256": family_hash,
        "collected_at": now,
        "source": store_spec,
        "object_lock": {"mode": posture.mode, "retain_days": posture.retain_days},
        "bucket_policy": store.bucket_policy(),
        "newest_object": newest_meta,
        "object_keys": [meta.key for meta in metas],
    }


def _families(bundle: dict, bodies: list[dict], posture: dict | None) -> tuple[str, str]:
    """(one family hash, problem). Every source that names a family must agree."""
    sources: list[tuple[str, str]] = []
    family = bundle.get("family")
    if isinstance(family, dict) and isinstance(family.get("family_id_sha256"), str):
        sources.append(("bundle", family["family_id_sha256"]))
    for body in bodies:
        value = body.get("family_id_sha256")
        if isinstance(value, str):
            sources.append(("checkpoint", value))
    if posture and isinstance(posture.get("family_id_sha256"), str):
        sources.append(("posture", posture["family_id_sha256"]))
    distinct = sorted({value for _, value in sources})
    if len(distinct) > 1:
        named = ", ".join(f"{origin} {value[:16]}…" for origin, value in sources)
        return distinct[0], f"the family digest is not one value: {named}"
    return (distinct[0] if distinct else ""), ""


def checkpoint_records(paths: list[tuple[str, dict]]) -> list[dict]:
    """Turn `(name, body)` pairs into the bundle's `witness_checkpoints` shape.

    The name is the file the body came from. A file named `chk_000000000007.json`
    that carries `checkpoint_seq: 6` is a slot problem, so the name is kept on the
    record as `slot` and compared below.
    """
    records = []
    for name, body in paths:
        match = OBJECT_NAME.match(Path(name).name)
        records.append(
            {
                "checkpoint_seq": body.get("checkpoint_seq") if isinstance(body, dict) else None,
                "object": body,
                "slot": int(match.group(1)) if match else None,
                "name": Path(name).name,
            }
        )
    return records


def classify(
    bundle: object,
    *,
    logs: tuple | None = None,
    posture: dict | None = None,
    now: str = "",
) -> dict:
    """The RED P0 classification for one bundle (or checkpoint set).

    `bundle` is a `verify-bundle.json` document, or `{"witness_checkpoints": records}`
    built by `checkpoint_records`. `posture` is the parent's bucket record, if any.
    Returns `{severity, exit_code, alerts, checks, not_checked}`: `checks` has one row
    per entry of `CHECKS` with `status` in `pass` / `fail` / `not_checked`, so a reader
    sees every check that ran, not only the ones that failed.
    """
    alerts: list[dict] = []
    status: dict[str, str] = {code: "pass" for code, _, _ in CHECKS}
    details: dict[str, list[str]] = {}

    def fail(code: str, severity: str, detail: str) -> None:
        alerts.append(_alert(code, severity, detail))
        status[code] = "fail"
        details.setdefault(code, []).append(detail)

    def skip(code: str, detail: str) -> None:
        if status[code] == "pass":
            status[code] = "not_checked"
            details.setdefault(code, []).append(detail)

    if not isinstance(bundle, dict):
        for code, _severity, _trigger in CHECKS:
            skip(code, "the file is not a bundle object")
        alerts.append(_alert("MONITOR_CANNOT_RUN", AMBER, "the file is not a bundle object"))
        return _result(alerts, status, details)

    records = [item for item in bundle.get("witness_checkpoints") or [] if isinstance(item, dict)]
    records.sort(key=lambda item: item.get("checkpoint_seq") or 0)
    bodies: list[dict] = []
    schema_failures: list[str] = []
    for record in records:
        body = record.get("object")
        if not isinstance(body, dict):
            schema_failures.append(f"#{record.get('checkpoint_seq')}: no object")
            continue
        errors = checkpoint_module.schema_errors(body)
        if errors:
            schema_failures.append(f"#{record.get('checkpoint_seq')}: {errors[0]}")
            continue
        bodies.append(body)
        slot = record.get("slot")
        if isinstance(slot, int) and body.get("checkpoint_seq") != slot:
            schema_failures.append(
                f"{record.get('name')}: the file names slot {slot} but the body says {body.get('checkpoint_seq')}"
            )

    if not records or schema_failures:
        # The monitor raises here rather than compare (§1.2.6): a chain read from a
        # partial set of bodies would report a gap the bundle does not have.
        fail(
            "MONITOR_CANNOT_RUN",
            AMBER,
            "; ".join(schema_failures[:3]) if schema_failures else "the bundle contains no checkpoints to classify",
        )
        for code, _severity, _trigger in CHECKS:
            skip(code, "the classification stopped at an unreadable checkpoint")
        status["MONITOR_CANNOT_RUN"] = "fail"
        return _result(alerts, status, details)

    family_hash, family_problem = _families(bundle, bodies, posture)
    if family_problem:
        fail("MONITOR_CANNOT_RUN", AMBER, family_problem)

    # -- WORM posture, supplied by the parent from her own bucket ------------
    if posture is None:
        for code in ("WORM_LOCK_UNVERIFIED", "WORM_OBJECT_RETENTION_MISSING", "WORM_OBJECT_RETENTION_EXPIRED", "WORM_TOKEN_OVERBROAD"):
            skip(code, "no posture record was supplied")
    else:
        if family_problem:
            # The scope rule is stated per family prefix; with two family digests in
            # play there is no prefix to judge the token against, and a guess would
            # report the honest bucket as overbroad.
            skip("WORM_TOKEN_OVERBROAD", "the family digest is ambiguous")
        else:
            policy = posture.get("bucket_policy")
            scope = check_write_scope(policy, family_hash) if family_hash else ("bucket_policy_unreadable",)
            if scope:
                fail("WORM_TOKEN_OVERBROAD", RED, "; ".join(scope))
        lock = posture.get("object_lock")
        problems: list[str] = []
        if not isinstance(lock, dict):
            problems.append("object_lock_absent")
        else:
            mode = lock.get("mode")
            days = lock.get("retain_days")
            if mode != "COMPLIANCE":
                problems.append(f"lock_mode_{mode or 'absent'}")
            if not isinstance(days, int) or days < RETENTION_FLOOR_DAYS:
                problems.append(f"retention_{days if days is not None else 'absent'}_below_{RETENTION_FLOOR_DAYS}_days")
        if problems:
            fail("WORM_LOCK_UNVERIFIED", RED, "; ".join(problems))
        newest = posture.get("newest_object")
        if not isinstance(newest, dict):
            skip("WORM_OBJECT_RETENTION_MISSING", "the posture record names no newest object")
            skip("WORM_OBJECT_RETENTION_EXPIRED", "the posture record names no newest object")
        else:
            retention = str(newest.get("retention_mode") or "").upper()
            if retention != "COMPLIANCE":
                fail("WORM_OBJECT_RETENTION_MISSING", RED, f"mode={retention or 'missing'}")
            retain_until = _instant(newest.get("retain_until"))
            moment = _instant(now)
            if retain_until is not None and moment is not None and retain_until <= moment:
                fail("WORM_OBJECT_RETENTION_EXPIRED", RED, f"retain_until={newest.get('retain_until')}")
        keys = posture.get("object_keys")
        if isinstance(keys, list) and keys:
            sequences = [
                checkpoint_module.parse_key(str(key))[1] for key in keys if checkpoint_module.KEY_PATTERN.match(str(key))
            ]
            bad = [str(key) for key in keys if not checkpoint_module.KEY_PATTERN.match(str(key))]
            if bad:
                fail("CHECKPOINT_GAP_OR_FORK", RED, f"keys outside the checkpoint shape: {', '.join(bad[:3])}")
            if len(sequences) != len(set(sequences)):
                fail("CHECKPOINT_GAP_OR_FORK", RED, "two objects share one checkpoint slot")
            if not family_problem:
                for key in keys:
                    match = checkpoint_module.KEY_PATTERN.match(str(key))
                    if match and family_hash and match.group("family") != family_hash:
                        fail("CHECKPOINT_GAP_OR_FORK", RED, f"{key} names another family")

    # -- the chain: slots, links, audit monotonicity ---------------------------
    previous: dict | None = None
    seen_slots: dict[int, str] = {}
    for record in records:
        body = record.get("object")
        if not isinstance(body, dict):
            continue
        sequence = body.get("checkpoint_seq")
        digest = checkpoint_module.canonical_sha256(body)
        if isinstance(sequence, int):
            if sequence in seen_slots:
                same = seen_slots[sequence] == digest
                fail(
                    "CHECKPOINT_GAP_OR_FORK",
                    RED,
                    f"slot #{sequence} appears twice ({'identical copy' if same else 'rewritten with different contents'})",
                )
            else:
                seen_slots[sequence] = digest
        if previous is not None:
            earlier = previous.get("checkpoint_seq")
            if isinstance(sequence, int) and isinstance(earlier, int) and sequence != earlier + 1:
                fail("CHECKPOINT_GAP_OR_FORK", RED, f"{earlier} -> {sequence}")
            if body.get("prev_checkpoint_sha256") != previous.get("_digest"):
                fail("CHECKPOINT_GAP_OR_FORK", RED, f"#{sequence} does not link to #{earlier}")
            now_seq = int(body.get("audit_seq") or 0)
            before_seq = int(previous.get("audit_seq") or 0)
            if now_seq < before_seq:
                fail("AUDIT_HISTORY_FORK_DETECTED", RED, f"audit_seq {before_seq} -> {now_seq}")
            elif now_seq == before_seq and body.get("audit_head_hash") != previous.get("audit_head_hash"):
                fail("AUDIT_HISTORY_FORK_DETECTED", RED, f"audit head changed at audit_seq {now_seq}")
        previous = dict(body)
        previous["_digest"] = digest

    # -- devices: rollback, fork, emergency stop, membership -------------------
    last_heads: dict[str, dict] = {}
    for body in bodies:
        heads = body.get("device_batch_heads")
        if not isinstance(heads, list):
            continue
        for head in heads:
            if not isinstance(head, dict):
                continue
            device = str(head.get("device_id_sha256"))
            known = last_heads.get(device)
            if known is not None:
                seq = int(head.get("last_sync_seq") or 0)
                if seq < int(known.get("last_sync_seq") or 0):
                    fail(
                        "DEVICE_BATCH_ROLLBACK_OR_FORK",
                        RED,
                        f"device {device[:12]}… {known.get('last_sync_seq')} -> {seq}",
                    )
                elif seq == int(known.get("last_sync_seq") or 0) and head.get("last_batch_sha256") != known.get(
                    "last_batch_sha256"
                ):
                    fail("DEVICE_BATCH_ROLLBACK_OR_FORK", RED, f"device {device[:12]}… two batches at local_seq {seq}")
            last_heads[device] = head
    if bodies:
        for device in bodies[-1].get("emergency_stop_devices") or []:
            fail("EMERGENCY_STOP_COLLECTION", RED, f"device {str(device)[:12]}…")
        previous_membership = ""
        for body in bodies:
            membership = str(body.get("membership_set_sha256") or "")
            if membership and previous_membership and membership != previous_membership:
                fail("MEMBERSHIP_SET_CHANGED", RED, f"{previous_membership[:16]}… -> {membership[:16]}…")
            if membership:
                previous_membership = membership

    # -- Rekor: the pending-retry streak, and the embedded entry --------------
    streak = 0
    for body in reversed(bodies):
        if str(body.get("rekor_status") or "anchored") == "pending_retry":
            streak += 1
        else:
            break
    if streak > PENDING_RETRY_LIMIT:
        fail("REKOR_PENDING_RETRY_EXCEEDED", RED, f"{streak} consecutive unanchored checkpoints")

    newest_body = bodies[-1] if bodies else None
    if newest_body is not None and isinstance(newest_body.get("rekor_entry"), dict):
        entry = newest_body["rekor_entry"]
        verdict = rekor.verify_entry_set(entry, logs if logs is not None else rekor.PINNED_LOGS)
        if not verdict.ok:
            fail("REKOR_DIGEST_MISMATCH", RED, verdict.reason)
        else:
            try:
                anchored = rekor.artifact_digest(entry)
            except rekor.RekorError as error:
                anchored = ""
                fail("REKOR_DIGEST_MISMATCH", RED, f"entry unreadable: {error}")
            if anchored and anchored != checkpoint_module.canonical_sha256(newest_body):
                fail("REKOR_DIGEST_MISMATCH", RED, "the entry is about a different checkpoint")

    return _result(alerts, status, details)


def _result(alerts: list[dict], status: dict[str, str], details: dict[str, list[str]]) -> dict:
    rows = [
        _check_row(code, severity, status[code], "; ".join(details.get(code, [])))
        for code, severity, _trigger in CHECKS
    ]
    severity = RED if any(alert["severity"] == RED for alert in alerts) else (AMBER if alerts else GREEN)
    if any(alert["code"] == "MONITOR_CANNOT_RUN" for alert in alerts):
        exit_code = EXIT_CANNOT_RUN
    else:
        exit_code = EXIT_RED if severity == RED else EXIT_OK
    return {
        "severity": severity,
        "exit_code": exit_code,
        "alerts": alerts,
        "checks": rows,
        "not_checked": [{"rows": code, "reason": reason} for code, reason in NOT_CHECKED],
    }


# --------------------------------------------------------------------------- reading


def read_checkpoint_directory(path: str | Path) -> list[tuple[str, dict]]:
    """Every `chk_<012d>.json` under `path`, as `(relative name, body)` pairs.

    A file that is not JSON, or is not an object, is a hard error: a directory half
    read is a verification that half ran.
    """
    root = Path(path)
    if not root.is_dir():
        raise ValueError(f"{root} is not a directory")
    out: list[tuple[str, dict]] = []
    for file in sorted(root.rglob("*.json")):
        if file.name in ("worm-lock.json", "worm-policy.json") or file.name.endswith(".meta.json"):
            continue
        if not OBJECT_NAME.match(file.name):
            continue
        try:
            body = json.loads(file.read_text("utf-8"))
        except json.JSONDecodeError as error:
            raise ValueError(f"{file}: {error}") from None
        out.append((file.relative_to(root).as_posix(), body))
    return out


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--bundle", help="a verify-bundle.json document")
    source.add_argument("--checkpoints", help="a directory of chk_<012d>.json objects")
    source.add_argument("--collect", help="build a posture record from local:<dir> or s3:<endpoint>|<bucket>|<region>")
    parser.add_argument("--posture", default="", help="the parent's bucket posture record")
    parser.add_argument("--family-hash", default="", help="with --collect: the family digest in the keys")
    parser.add_argument("--out", default="", help="with --collect: write the posture record here")
    parser.add_argument("--now", default="", help="ISO-8601 instant, for a replay")
    parser.add_argument("--json", action="store_true", dest="as_json", help="print the classification as JSON")
    args = parser.parse_args(argv)

    if args.collect:
        if not args.family_hash:
            print("posture: --collect needs --family-hash", file=sys.stderr)
            return EXIT_CANNOT_RUN
        try:
            record = collect_posture(args.collect, args.family_hash, now=args.now)
        except (worm_store.StoreError, OSError) as error:
            print(f"posture: cannot read {args.collect}: {error}", file=sys.stderr)
            return EXIT_CANNOT_RUN
        rendered = json.dumps(record, indent=2, sort_keys=True) + "\n"
        if args.out:
            Path(args.out).expanduser().write_text(rendered, "utf-8")
            print(f"posture: wrote {args.out}")
        else:
            print(rendered, end="")
        return EXIT_OK

    try:
        if args.bundle:
            bundle = json.loads(Path(args.bundle).expanduser().read_text("utf-8"))
        else:
            pairs = read_checkpoint_directory(args.checkpoints)
            bundle = {"witness_checkpoints": checkpoint_records(pairs)}
        posture = load_posture(args.posture) if args.posture else None
    except (OSError, json.JSONDecodeError, ValueError) as error:
        print(f"posture: {error}", file=sys.stderr)
        return EXIT_CANNOT_RUN

    result = classify(bundle, posture=posture, now=args.now)
    if args.as_json:
        print(json.dumps(result, indent=2, sort_keys=True))
    else:
        print(f"{result['severity']}  exit {result['exit_code']}")
        for row in result["checks"]:
            print(f"  {row['status'].upper():11s} {row['severity']:5s} {row['code']}: {row['detail']}")
        for item in result["not_checked"]:
            print(f"  NOT CHECKED {item['rows']}: {item['reason']}")
    return result["exit_code"]


if __name__ == "__main__":
    raise SystemExit(main())
