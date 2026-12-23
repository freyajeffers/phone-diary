#!/usr/bin/env python3
"""Verify a `verify-bundle.json` offline, and derive every number a cover sheet may print.

What a bundle is
----------------

An export a parent (or a court, or a mediator) can check years from now with nothing but
this repository and the file: the hourly witness checkpoints the parent's own bucket holds,
each device's sync proofs, and the rows those proofs cover — plus the Sigstore entries that
anchored the checkpoints in a public log.

Why the checks are shaped the way they are
------------------------------------------

* **Fail closed on an empty list.** An empty `witness_checkpoints` or `devices` array is not
  "nothing to check", it is a bundle that proves nothing, and a verifier that says OK to it
  is a verifier an attacker can satisfy by deleting a key (`R9-VF-01`).
* **An out-of-band floor.** The bundle's own claims about which checkpoints exist cannot be
  the floor, or truncating the export would be indistinguishable from a short chain. The
  floor comes from the parent's `last_ok.json` or the command line.
* **Genesis.** A chain that starts at #1 must point at sixty-four zeroes; a chain that
  starts later needs the floor to explain why.
* **Staleness from the log's clock.** `now - integratedTime > 3h` is `stale_bundle`, because
  the only timestamp in the file the exporter cannot choose is the one Sigstore signed.
* **Rows against the witness, not against the device.** A batch's digest cannot be
  recomputed from stored rows: `ingest_events_for_device()` rewrites the payload on the way
  in (consent-stripped screen text, coarsened location), so the phone's `batch_sha256` names
  bytes the server never kept. What *can* be recomputed is the digest of the rows that were
  kept, and that value is the one the checkpoint witnessed in
  `device_batch_heads[].last_batch_sha256`. That is the Link-2↔3 check: drop, reorder or
  edit a row and either its proof's digest or its witnessed head stops matching.
* **Daily counts against the witness.** The split-view attack (`ADV-7`, `R6-03`) is a portal
  that filters rows out of a page while every hash stays valid. A checkpoint carries a
  zero-PII `daily_counts` array; the verifier counts the rows it was given per UTC day and
  refuses a disagreement. Filtering rows out of the export now breaks the proof.
* **The summary is not evidence.** `bundle["summary"]` is ignored entirely, and the tests
  assert that changing it changes nothing in the output.
"""

from __future__ import annotations

import datetime as dt
import hashlib
import json
import sys
from dataclasses import dataclass, field
from pathlib import Path

_HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(_HERE.parent / "witness"))

import canonical  # noqa: E402
import rekor  # noqa: E402

BUNDLE_VERSION = 1
STALE_AFTER = dt.timedelta(hours=3)


@dataclass(frozen=True)
class Finding:
    code: str
    detail: str = ""

    def sentence(self) -> str:
        return SENTENCES.get(self.code, self.code)


@dataclass
class Derived:
    """Every number the cover sheet prints, computed from rows that passed verification."""

    checkpoints: int = 0
    devices: int = 0
    proofs: int = 0
    events: int = 0
    anchored_checkpoints: int = 0
    rekor_log_indexes: list[int] = field(default_factory=list)
    first_observed_at: str = ""
    last_observed_at: str = ""
    daily_event_counts: dict[str, int] = field(default_factory=dict)
    per_device_event_counts: dict[str, int] = field(default_factory=dict)
    evicted_events: int = 0
    unanchored_clock_events: int = 0
    highest_checkpoint_seq: int = 0
    lowest_checkpoint_seq: int = 0

    def as_dict(self) -> dict:
        return {
            "checkpoints": self.checkpoints,
            "devices": self.devices,
            "proofs": self.proofs,
            "events": self.events,
            "anchored_checkpoints": self.anchored_checkpoints,
            "rekor_log_indexes": self.rekor_log_indexes,
            "first_observed_at": self.first_observed_at,
            "last_observed_at": self.last_observed_at,
            "daily_event_counts": self.daily_event_counts,
            "per_device_event_counts": self.per_device_event_counts,
            "evicted_events": self.evicted_events,
            "unanchored_clock_events": self.unanchored_clock_events,
            "lowest_checkpoint_seq": self.lowest_checkpoint_seq,
            "highest_checkpoint_seq": self.highest_checkpoint_seq,
        }


@dataclass
class Result:
    findings: list[Finding] = field(default_factory=list)
    derived: Derived = field(default_factory=Derived)
    bundle: dict = field(default_factory=dict)

    @property
    def ok(self) -> bool:
        return not self.findings

    def as_dict(self) -> dict:
        return {
            "ok": self.ok,
            "findings": [{"code": f.code, "detail": f.detail, "sentence": f.sentence()} for f in self.findings],
            "derived": self.derived.as_dict(),
        }


SENTENCES = {
    "bundle_unreadable": "The file is not a verification bundle.",
    "bundle_version_unsupported": "This verifier does not understand that bundle version.",
    "empty_witness_checkpoints": "The bundle contains no witness checkpoints, so it proves nothing.",
    "empty_devices": "The bundle names no devices.",
    "device_unreadable": "A device entry cannot be read.",
    "checkpoint_unreadable": "A checkpoint entry cannot be read.",
    "checkpoint_digest_mismatch": "A checkpoint's contents do not hash to the digest it claims.",
    "checkpoint_seq_mismatch": "A checkpoint's object and its index disagree.",
    "checkpoint_gap": "A checkpoint is missing from the chain.",
    "checkpoint_fork": "A checkpoint does not link to the one before it.",
    "genesis_mismatch": "The first checkpoint does not point at sixty-four zeroes.",
    "audit_fork": "The audit log history was rewritten or truncated.",
    "truncated_chain": "The bundle starts part-way through the chain with nothing to floor it.",
    "unexplained_truncation": "The bundle starts later than the out-of-band floor explains.",
    "below_floor": "The bundle is older than the floor it was checked against.",
    "unanchored_bundle": "No checkpoint in the bundle is anchored in the public transparency log.",
    "stale_bundle": "The newest public timestamp is more than three hours old.",
    "rekor_set_invalid": "A transparency-log proof does not verify against the pinned Sigstore key.",
    "rekor_digest_mismatch": "A transparency-log entry is about a different checkpoint.",
    "rekor_entry_unreadable": "A transparency-log entry cannot be read.",
    "rekor_index_not_monotonic": "Transparency-log entries are not in log order.",
    "rekor_anchor_unknown_checkpoint": "A transparency-log entry names a checkpoint the bundle does not contain.",
    "proof_unreadable": "A sync proof entry cannot be read.",
    "proof_without_rows": "A sync proof has no rows in the bundle.",
    "proof_row_count_mismatch": "A sync proof's row count disagrees with its events.",
    "proof_row_range_mismatch": "A sync proof's local_seq range disagrees with its events.",
    "proof_rows_mismatch": "A sync proof's rows do not hash to the digest it claims.",
    "local_seq_gap": "A device's event stream has a gap.",
    "row_device_mismatch": "A row belongs to a different device than its proof.",
    "batch_head_unwitnessed": "A checkpoint names a device position that no proof in the bundle covers.",
    "batch_head_mismatch": "A device's rows do not hash to the value the witness recorded.",
    "device_rollback": "A device's stream went backwards between checkpoints.",
    "device_fork": "Two different batches claim the same position in a device's stream.",
    "daily_count_mismatch": "The rows in the bundle disagree with the daily count the witness recorded.",
    "merge_record_unreadable": "A merge record cannot be read.",
    "merge_record_tampered": "A merge record's numbers do not hash to the digest it claims.",
    "merge_device_unknown": "A merge record names a device the bundle does not list.",
    "merge_alias_dangling": "A merge record's absorbed device is not a tombstone of its survivor.",
    "merge_duplicate_count": "A merge record's duplicate count disagrees with the ids it lists.",
}


def _parse_instant(value: object) -> dt.datetime | None:
    if not isinstance(value, str) or not value:
        return None
    try:
        return dt.datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return None


def _iso(moment: dt.datetime) -> str:
    return moment.astimezone(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def verify_bundle(
    bundle: dict,
    *,
    now: dt.datetime | None = None,
    min_checkpoint_seq: int | None = None,
    max_age: dt.timedelta = STALE_AFTER,
    logs: tuple | None = None,
) -> Result:
    now = now or dt.datetime.now(dt.timezone.utc)
    result = Result(bundle=bundle)
    findings = result.findings
    derived = result.derived

    if not isinstance(bundle, dict):
        findings.append(Finding("bundle_unreadable"))
        return result
    if bundle.get("bundle_version") != BUNDLE_VERSION:
        findings.append(Finding("bundle_version_unsupported", str(bundle.get("bundle_version"))))

    checkpoints = [item for item in bundle.get("witness_checkpoints") or [] if isinstance(item, dict)]
    devices = [item for item in bundle.get("devices") or [] if isinstance(item, dict)]
    devices_by_id = {str(item.get("device_id_sha256")): item for item in devices}
    proofs = [item for item in bundle.get("device_sync_proofs") or [] if isinstance(item, dict)]
    events = [item for item in bundle.get("events") or [] if isinstance(item, dict)]

    if not bundle.get("witness_checkpoints"):
        findings.append(Finding("empty_witness_checkpoints"))
    if not bundle.get("devices"):
        findings.append(Finding("empty_devices"))

    for index, device in enumerate(bundle.get("devices") or []):
        if not isinstance(device, dict) or not isinstance(device.get("device_id_sha256"), str):
            findings.append(Finding("device_unreadable", str(index)))
    derived.devices = len({str(item.get("device_id_sha256")) for item in devices})

    # -- checkpoints: digest, chain, audit monotonicity, anchors ----------
    checkpoints.sort(key=lambda item: item.get("checkpoint_seq") or 0)
    previous: dict | None = None
    anchored_indexes: list[int] = []
    digests: dict[int, str] = {}
    for record in bundle.get("witness_checkpoints") or []:
        if not isinstance(record, dict) or not isinstance(record.get("object"), dict):
            findings.append(Finding("checkpoint_unreadable"))
            continue
        body = record["object"]
        computed = canonical.canonical_sha256(body)
        if record.get("checkpoint_sha256") != computed:
            findings.append(Finding("checkpoint_digest_mismatch", str(record.get("checkpoint_seq"))))
        if record.get("checkpoint_seq") != body.get("checkpoint_seq"):
            findings.append(Finding("checkpoint_seq_mismatch", str(record.get("checkpoint_seq"))))
        if previous is not None:
            if body.get("checkpoint_seq") != previous["body"].get("checkpoint_seq", 0) + 1:
                findings.append(
                    Finding(
                        "checkpoint_gap",
                        f"{previous['body'].get('checkpoint_seq')} -> {body.get('checkpoint_seq')}",
                    )
                )
            if body.get("prev_checkpoint_sha256") != previous["digest"]:
                findings.append(Finding("checkpoint_fork", str(body.get("checkpoint_seq"))))
            if int(body.get("audit_seq") or 0) < int(previous["body"].get("audit_seq") or 0):
                findings.append(Finding("audit_fork", "audit_seq went backwards"))
            elif (
                int(body.get("audit_seq") or 0) == int(previous["body"].get("audit_seq") or 0)
                and body.get("audit_head_hash") != previous["body"].get("audit_head_hash")
            ):
                findings.append(Finding("audit_fork", "audit head changed without growth"))
        elif body.get("checkpoint_seq") == 1 and body.get("prev_checkpoint_sha256") != canonical.zero_hash():
            findings.append(Finding("genesis_mismatch", "first checkpoint does not point at 64 zeroes"))

        previous = {"body": body, "digest": computed}
        digests[int(body.get("checkpoint_seq") or 0)] = computed

    # Anchors live at the bundle level rather than inside the checkpoint body: the log entry
    # names the checkpoint's digest, so it can only exist after that digest does. Recording it
    # inside the body would make the body depend on its own hash.
    for anchor in bundle.get("rekor_anchors") or []:
        if not isinstance(anchor, dict) or not isinstance(anchor.get("entry"), dict):
            findings.append(Finding("rekor_entry_unreadable", "anchor unreadable"))
            continue
        entry = anchor["entry"]
        sequence = anchor.get("checkpoint_seq")
        verdict = rekor.verify_entry_set(entry, logs if logs is not None else rekor.PINNED_LOGS)
        if not verdict.ok:
            findings.append(Finding("rekor_set_invalid", f"{verdict.reason} at {sequence}"))
            continue
        try:
            anchored = rekor.artifact_digest(entry)
        except rekor.RekorError as error:
            findings.append(Finding("rekor_entry_unreadable", str(error)))
            continue
        expected = digests.get(int(sequence)) if isinstance(sequence, int) else None
        if expected is None:
            findings.append(Finding("rekor_anchor_unknown_checkpoint", str(sequence)))
        elif anchored != expected:
            findings.append(Finding("rekor_digest_mismatch", str(sequence)))
        index = entry.get("logIndex")
        if isinstance(index, int):
            anchored_indexes.append(index)
        derived.anchored_checkpoints += 1

    for earlier, later in zip(anchored_indexes, anchored_indexes[1:]):
        if later <= earlier:
            findings.append(Finding("rekor_index_not_monotonic", str(later)))
            break
    derived.rekor_log_indexes = anchored_indexes
    derived.checkpoints = len(checkpoints)

    # -- floor, truncation, staleness ------------------------------------
    if checkpoints:
        highest = int(checkpoints[-1].get("checkpoint_seq") or 0)
        lowest = int(checkpoints[0].get("checkpoint_seq") or 0)
        derived.highest_checkpoint_seq = highest
        derived.lowest_checkpoint_seq = lowest
        if min_checkpoint_seq is not None and highest < min_checkpoint_seq:
            findings.append(Finding("below_floor", f"highest {highest} < floor {min_checkpoint_seq}"))
        if lowest > 1:
            if min_checkpoint_seq is None:
                findings.append(Finding("truncated_chain", f"bundle starts at {lowest} with no out-of-band floor"))
            elif lowest > min_checkpoint_seq + 1:
                findings.append(
                    Finding(
                        "unexplained_truncation",
                        f"starts at {lowest} but floor is {min_checkpoint_seq}",
                    )
                )
        integrated: list[dt.datetime] = []
        for anchor in bundle.get("rekor_anchors") or []:
            entry = anchor.get("entry") if isinstance(anchor, dict) else None
            stamp = entry.get("integratedTime") if isinstance(entry, dict) else None
            if isinstance(stamp, int):
                integrated.append(dt.datetime.fromtimestamp(stamp, dt.timezone.utc))
        if not integrated:
            findings.append(Finding("unanchored_bundle"))
        else:
            newest = max(integrated)
            if now - newest > max_age:
                hours = int((now - newest).total_seconds() // 3600)
                findings.append(Finding("stale_bundle", f"{hours}h old"))

    # -- rows, proofs and the witnessed batch heads ----------------------
    rows_by_proof: dict[str, list[dict]] = {}
    for event in events:
        rows_by_proof.setdefault(str(event.get("sync_proof_id")), []).append(event)

    proof_by_device: dict[str, list[dict]] = {}
    for proof in bundle.get("device_sync_proofs") or []:
        if not isinstance(proof, dict):
            findings.append(Finding("proof_unreadable"))
            continue
        derived.proofs += 1
        rows = sorted(rows_by_proof.get(str(proof.get("proof_id")), []), key=lambda row: row.get("local_seq") or 0)
        if not rows:
            findings.append(Finding("proof_without_rows", str(proof.get("proof_id"))))
            continue
        if len(rows) != proof.get("event_count"):
            findings.append(Finding("proof_row_count_mismatch", str(proof.get("proof_id"))))
        if rows[0].get("local_seq") != proof.get("local_seq_from") or rows[-1].get(
            "local_seq"
        ) != proof.get("local_seq_to"):
            findings.append(Finding("proof_row_range_mismatch", str(proof.get("proof_id"))))
        for earlier, later in zip(rows, rows[1:]):
            if (later.get("local_seq") or 0) != (earlier.get("local_seq") or 0) + 1:
                findings.append(Finding("local_seq_gap", f"{proof.get('proof_id')} at {later.get('local_seq')}"))
                break
        for row in rows:
            if row.get("device_id_sha256") != proof.get("device_id_sha256"):
                findings.append(Finding("row_device_mismatch", str(proof.get("proof_id"))))
                break
        rows_digest = canonical.canonical_sha256(rows)
        if rows_digest != proof.get("rows_sha256"):
            findings.append(Finding("proof_rows_mismatch", str(proof.get("proof_id"))))
        proof_by_device.setdefault(str(proof.get("device_id_sha256")), []).append(
            {"proof": proof, "rows_digest": rows_digest, "last_seq": proof.get("local_seq_to")}
        )

    newest_body = checkpoints[-1].get("object") if checkpoints else None
    if isinstance(newest_body, dict):
        for head in newest_body.get("device_batch_heads") or []:
            if not isinstance(head, dict):
                continue
            device = str(head.get("device_id_sha256"))
            candidates = [
                item for item in proof_by_device.get(device, []) if item["last_seq"] == head.get("last_sync_seq")
            ]
            if not candidates:
                findings.append(Finding("batch_head_unwitnessed", device[:12] + "…"))
                continue
            if not any(item["rows_digest"] == head.get("last_batch_sha256") for item in candidates):
                findings.append(Finding("batch_head_mismatch", device[:12] + "…"))

    # -- per-device progression across checkpoints -----------------------
    last_heads: dict[str, dict] = {}
    for record in checkpoints:
        heads = record.get("object", {}).get("device_batch_heads")
        if not isinstance(heads, list):
            continue
        for head in heads:
            if not isinstance(head, dict):
                continue
            device = str(head.get("device_id_sha256"))
            known = last_heads.get(device)
            if known is not None:
                if int(head.get("last_sync_seq") or 0) < int(known.get("last_sync_seq") or 0):
                    findings.append(Finding("device_rollback", device[:12] + "…"))
                elif (
                    int(head.get("last_sync_seq") or 0) == int(known.get("last_sync_seq") or 0)
                    and head.get("last_batch_sha256") != known.get("last_batch_sha256")
                ):
                    findings.append(Finding("device_fork", device[:12] + "…"))
            last_heads[device] = head

    # -- daily counts, derived from rows, compared with the witness ------
    daily: dict[str, int] = {}
    per_device: dict[str, int] = {}
    observed: list[dt.datetime] = []
    for event in events:
        derived.events += 1
        day = str(event.get("observed_at") or "")[:10]
        if day:
            daily[day] = daily.get(day, 0) + 1
        device = str(event.get("device_id_sha256"))
        per_device[device] = per_device.get(device, 0) + 1
        if event.get("evicted") is True:
            derived.evicted_events += 1
        clock_state = event.get("clock_state")
        if clock_state and clock_state != "trusted":
            derived.unanchored_clock_events += 1
        stamp = _parse_instant(event.get("observed_at"))
        if stamp is not None:
            observed.append(stamp)
    derived.daily_event_counts = daily
    derived.per_device_event_counts = per_device
    if observed:
        derived.first_observed_at = _iso(min(observed))
        derived.last_observed_at = _iso(max(observed))

    witnessed: dict[str, int] = {}
    for record in checkpoints:
        counts = record.get("object", {}).get("daily_counts")
        if not isinstance(counts, list):
            continue
        for entry in counts:
            if isinstance(entry, dict) and isinstance(entry.get("day"), str):
                witnessed[entry["day"]] = int(entry.get("events") or 0)
    export_day = str(bundle.get("exported_at") or "")[:10]
    for day, count in sorted(witnessed.items()):
        if export_day and day >= export_day:
            continue
        if daily.get(day, 0) != count:
            findings.append(
                Finding("daily_count_mismatch", f"{day}: rows {daily.get(day, 0)} vs witness {count}")
            )

    # -- merged phone entities --------------------------------------------
    # A re-enrolled phone leaves two rows; a merge records which one became the other.
    # The record's digest is the server's own formula over its numbers, so an edited
    # offset or event count stops matching. What a reader can then still check is that
    # the absorbed row is a tombstone naming its survivor: a merge that points nowhere
    # is not a merge.
    for record in bundle.get("merge_records") or []:
        if not isinstance(record, dict):
            findings.append(Finding("merge_record_unreadable"))
            continue
        if record.get("record_sha256") != merge_record_sha256(record):
            findings.append(Finding("merge_record_tampered", str(record.get("id"))))
            continue
        # Merge records name devices by their raw id (they are an internal record); the
        # exported device list is salted digests. `merge_device_aliases` is the exporter's
        # map from one to the other, and a record whose ids it cannot map is unreadable
        # here rather than silently unchecked.
        aliases = bundle.get("merge_device_aliases") or {}
        survivor_key = aliases.get(str(record.get("survivor_device_id")))
        absorbed_key = aliases.get(str(record.get("absorbed_device_id")))
        survivor = devices_by_id.get(str(survivor_key)) if survivor_key is not None else None
        absorbed = devices_by_id.get(str(absorbed_key)) if absorbed_key is not None else None
        if survivor is None or absorbed is None:
            findings.append(Finding("merge_device_unknown", str(record.get("id"))))
            continue
        if (
            absorbed.get("tombstone_kind") != "merged"
            or str(absorbed.get("merged_into_device_id")) != str(survivor_key)
        ):
            findings.append(Finding("merge_alias_dangling", str(record.get("id"))))
            continue
        ids = record.get("duplicate_event_ids")
        if int(record.get("duplicate_events") or 0) != (len(ids) if isinstance(ids, list) else 0):
            findings.append(Finding("merge_duplicate_count", str(record.get("id"))))

    return result


def merge_record_sha256(record: dict) -> str:
    """The server's digest of one merge record (`pd_merge_record_sha256`).

    The shared event ids are joined sorted with commas: jsonb's own text output is a
    Postgres rendering, not a portable one, so the export and this recomputation agree
    on an explicit form instead.
    """
    ids = sorted(str(value) for value in (record.get("duplicate_event_ids") or []))
    text = (
        "pd_merge_record_v1|"
        f"{record.get('survivor_device_id')}|{record.get('absorbed_device_id')}|"
        f"{int(record.get('seq_offset') or 0)}|{int(record.get('absorbed_events') or 0)}|"
        f"{int(record.get('duplicate_events') or 0)}|{int(record.get('checkpoint_seq') or 0)}|"
        + ",".join(ids)
    )
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def load(path: str | Path) -> dict:
    return json.loads(Path(path).read_text("utf-8"))
