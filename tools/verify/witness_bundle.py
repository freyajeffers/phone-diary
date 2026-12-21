#!/usr/bin/env python3
"""Verify a dead-man monitoring bundle: a directory or zip of WORM checkpoints.

What this is
------------

The parent's dead-man monitor (`tools/witness/deadman_monitor.py`) watches
`checkpoints/<family>/chk_<012d>.json` in a bucket she owns. When something looks
wrong she needs to hand someone else -- a mediator, a court, a maintainer who is not
her -- the exact objects it saw, and that file has to be checkable years later with no
network, no bucket credentials and no trust in whoever assembled it.

So a *witness bundle* is the smallest thing that can carry that:

```
checkpoints/<family_id_sha256>/chk_<012d checkpoint_seq>.json   one per slot
worm-policy.json                                                the write token's authority
worm-lock.json                                                  Object Lock posture (optional)
last_ok.json                                                    the parent-origin heartbeat
```

packed as a directory or a zip. Nothing in it is trusted: every checkpoint is
re-parsed against the contract's schema (`docs/specs/KB-S0-5A2-contract.md` §2.2),
re-hashed, re-linked and re-classified here.

Why each check exists
---------------------

* **Fail closed on nothing.** A bundle with no checkpoints proves nothing, and a
  verifier that says OK to it is satisfied by deleting a file (`R9-VF-01`).
* **A slot is written once.** That is the WORM promise (`§2.3`). In a zip the same slot
  can genuinely appear twice (a second `PUT` archived over the first, or a repack that
  appended instead of replacing), and a reader that keeps a dict of name -> bytes
  silently keeps the last one. Here a duplicate is a finding, not a merge.
* **The key is the index.** `chk_<012d>` is zero-padded, so the listing is the order and
  a server-authored timestamp is not consulted (`R10-10`). A body whose
  `checkpoint_seq` disagrees with its key is a body filed under the wrong slot.
* **A token is scoped or it is not.** The write credential's authority is the bucket
  policy, so the policy travels in the bundle and is judged by the same rule the
  monitor uses (`worm_store.check_write_scope`): no destructive action, no write
  outside `checkpoints/<family>/` and `backups/<family>/` (`R9-WO-03`).
* **The floor comes from outside.** `last_ok.json` is written by the parent, beside
  her state, never in the bucket the server can write (`§1.6`). It is the only
  document here whose claim about *how far the chain got* is not authored by the host
  under watch, so it -- not the bundle -- supplies the floor.
* **RED is recomputed, not trusted.** The monitor's RED condition (`§1.4`) is
  recomputed from what the bundle holds and compared with what `last_ok.json`
  declares. A bundle that says "green" over a forked chain is the one lie this
  document can catch, and it is the lie that matters. The reverse is deliberately not
  a failure: silence- and clock-based REDs cannot be judged offline, so a declared RED
  with no recomputable cause is a note, never a pass or a fail dressed up as one.

Which findings count towards RED is not a judgement call: a finding counts exactly
when it is one of the monitor's own RED checks (§1.3), listed in `RED_REASONS`. A
bundle-level defect the monitor cannot see (a duplicated slot, an unsafe archive
member) fails the bundle without pretending to move the monitor's severity.

What it cannot judge offline, and says so
-----------------------------------------

`WITNESS_SILENT` / `WITNESS_NEVER_STARTED` (they need the storage's clock and the
monitor's first run), `CHECKPOINT_FUTURE_DATED` (needs each object's storage
timestamp), `DEVICE_DISAPPEARED_FROM_WITNESS` and `MEMBERSHIP_SET_CHANGED` (they need
the monitor's state file, which holds more than `last_ok.json` carries). Those are the
monitor's job; this verifier is what a third party can do without it, and the report
lists them as not judged instead of implying they were.
"""

from __future__ import annotations

import json
import sys
import zipfile
from dataclasses import dataclass, field
from pathlib import Path

_HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(_HERE))
sys.path.insert(0, str(_HERE.parent / "witness"))

import canonical  # noqa: E402
import checkpoint as checkpoint_module  # noqa: E402
import rekor  # noqa: E402
import worm_store  # noqa: E402

#: A single member larger than this is not a checkpoint; refuse it before reading it.
MAX_ENTRY_BYTES = 8 * 1024 * 1024
#: And neither is a bundle made of them.
MAX_TOTAL_BYTES = 64 * 1024 * 1024
#: Object Lock floor the contract requires of the bucket (§1.3 #1).
MIN_RETENTION_DAYS = 90

CHECKPOINTS_PREFIX = "checkpoints/"
POLICY_NAME = worm_store.POLICY_FILE  # worm-policy.json
LOCK_NAME = worm_store.LOCK_FILE  # worm-lock.json
LAST_OK_NAME = "last_ok.json"
SIDECAR_SUFFIX = worm_store.META_SUFFIX  # .meta.json

PASS = "PASS"
FAIL = "FAIL"
NOTE = "NOTE"

SENTENCES = {
    "witness_bundle_unreadable": "The bundle is not a readable directory or zip.",
    "witness_bundle_unsafe_entry": "The bundle contains an entry a reader must not follow.",
    "witness_bundle_duplicate_entry": "The bundle contains the same entry twice.",
    "checkpoint_slot_written_twice": "A checkpoint slot was written more than once, which WORM forbids.",
    "checkpoint_key_invalid": "A file under checkpoints/ is not a checkpoint key.",
    "checkpoint_unreadable": "A checkpoint is not readable JSON.",
    "checkpoint_duplicate_json_key": "A checkpoint has the same JSON key twice.",
    "checkpoint_schema_invalid": "A checkpoint does not conform to the contract's schema.",
    "checkpoint_seq_mismatch": "A checkpoint's key and its body disagree about the sequence.",
    "checkpoint_family_mismatch": "A checkpoint names a family other than the one its key or siblings name.",
    "checkpoint_duplicate_slot": "Two checkpoint objects claim the same slot.",
    "empty_witness_checkpoints": "The bundle contains no witness checkpoints, so it proves nothing.",
    "checkpoint_gap": "A checkpoint is missing from the chain.",
    "checkpoint_fork": "A checkpoint does not link to the one before it.",
    "genesis_mismatch": "The first checkpoint does not point at sixty-four zeroes.",
    "audit_fork": "The audit log history was rewritten or truncated.",
    "device_rollback": "A device's stream went backwards between checkpoints.",
    "device_fork": "Two different batches claim the same position in a device's stream.",
    "last_ok_missing": "The bundle has no parent heartbeat, so nothing floors the chain.",
    "last_ok_unreadable": "The parent heartbeat cannot be read.",
    "last_ok_origin_not_parent": "The heartbeat does not claim to come from the parent.",
    "last_ok_state_unknown": "The heartbeat says it did not look, which is never a pass.",
    "last_ok_checkpoint_sha_mismatch": "The checkpoint the heartbeat names does not hash to what it recorded.",
    "below_floor": "The bundle is older than the floor it was checked against.",
    "truncated_chain": "The bundle starts part-way through the chain with nothing to floor it.",
    "unexplained_truncation": "The bundle starts later than the out-of-band floor explains.",
    "worm_token_overbroad": "The write token's policy can do more than append to this family's prefixes.",
    "worm_lock_unverified": "The recorded Object Lock posture is not the immutable one the contract requires.",
    "rekor_set_invalid": "A checkpoint's embedded transparency-log proof does not verify against the pinned key.",
    "rekor_digest_mismatch": "A checkpoint's embedded transparency-log entry is about a different checkpoint.",
}

#: The monitor's RED check each finding is evidence of (§1.3). A finding that is not
#: here is a bundle-level defect the monitor cannot observe, so it never moves RED.
RED_REASONS = {
    "checkpoint_gap": "CHECKPOINT_GAP_OR_FORK",
    "checkpoint_fork": "CHECKPOINT_GAP_OR_FORK",
    "genesis_mismatch": "CHECKPOINT_GAP_OR_FORK",
    "audit_fork": "AUDIT_HISTORY_FORK_DETECTED",
    "device_rollback": "DEVICE_BATCH_ROLLBACK_OR_FORK",
    "device_fork": "DEVICE_BATCH_ROLLBACK_OR_FORK",
    "below_floor": "CHECKPOINT_REGRESSION",
    "worm_token_overbroad": "WORM_TOKEN_OVERBROAD",
    "worm_lock_unverified": "WORM_LOCK_UNVERIFIED",
    "rekor_set_invalid": "REKOR_DIGEST_MISMATCH",
    "rekor_digest_mismatch": "REKOR_DIGEST_MISMATCH",
}

#: RED conditions the bundle cannot support. Listed so the report says what it did not
#: judge rather than implying it judged everything.
UNJUDGED_OFFLINE = (
    "WITNESS_SILENT/WITNESS_NEVER_STARTED (needs the storage clock and the monitor's first run)",
    "CHECKPOINT_FUTURE_DATED (needs each object's storage timestamp)",
    "DEVICE_DISAPPEARED_FROM_WITNESS/MEMBERSHIP_SET_CHANGED (needs the monitor's state file)",
)


@dataclass(frozen=True)
class Finding:
    code: str
    detail: str = ""

    def sentence(self) -> str:
        return SENTENCES.get(self.code, self.code)

    def as_dict(self) -> dict:
        return {"code": self.code, "detail": self.detail, "sentence": self.sentence()}


@dataclass(frozen=True)
class Check:
    """One line of the report: a named check, its verdict, and why."""

    name: str
    status: str
    reason: str = ""

    def as_dict(self) -> dict:
        return {"name": self.name, "status": self.status, "reason": self.reason}


@dataclass
class Severity:
    """The RED P0 classification: what the bundle implies, and what it declares.

    `confirmed` is True when the declaration is not contradicted by anything this
    verifier could recompute -- which includes a declared RED it cannot refute, since
    the silence and clock checks need inputs an offline bundle does not have.
    """

    recomputed: str = "GREEN"
    declared: str = ""
    confirmed: bool = False
    reasons: list[str] = field(default_factory=list)

    def as_dict(self) -> dict:
        return {
            "recomputed": self.recomputed,
            "declared": self.declared,
            "confirmed": self.confirmed,
            "reasons": self.reasons,
        }


@dataclass
class Result:
    findings: list[Finding] = field(default_factory=list)
    checks: list[Check] = field(default_factory=list)
    severity: Severity = field(default_factory=Severity)
    family: str = ""
    checkpoints: int = 0
    lowest: int = 0
    highest: int = 0
    kind: str = ""
    ignored: list[str] = field(default_factory=list)

    @property
    def failed_checks(self) -> list[str]:
        return [check.name for check in self.checks if check.status == FAIL]

    @property
    def ok(self) -> bool:
        """A bundle passes when it has no finding and no check failed.

        Both halves are needed: a finding is a defect the bundle *is*, a failed check
        is a claim the bundle *makes* that did not hold (the RED declaration).
        """
        return not self.findings and not self.failed_checks

    def as_dict(self) -> dict:
        return {
            "ok": self.ok,
            "kind": self.kind,
            "family_id_sha256": self.family,
            "checkpoints": self.checkpoints,
            "lowest_checkpoint_seq": self.lowest,
            "highest_checkpoint_seq": self.highest,
            "failed_checks": self.failed_checks,
            "severity": self.severity.as_dict(),
            "findings": [finding.as_dict() for finding in self.findings],
            "checks": [check.as_dict() for check in self.checks],
            "ignored": self.ignored,
        }


# --------------------------------------------------------------------------- loading


@dataclass
class Loaded:
    """Everything a bundle's container holds, before anything is believed."""

    path: Path
    kind: str = ""
    entries: dict[str, bytes] = field(default_factory=dict)
    duplicates: list[tuple[str, str]] = field(default_factory=list)
    unsafe: list[tuple[str, str]] = field(default_factory=list)


def _unsafe_reason(name: str) -> str:
    """Why an archive member must not be read, or '' when it is a plain relative path."""
    if not name:
        return "empty name"
    if name.startswith("/") or (len(name) > 1 and name[1] == ":"):
        return "absolute path"
    if "\\" in name:
        return "backslash in the name"
    if ".." in name.split("/"):
        return "parent-directory component"
    return ""


def load_bundle(path: str | Path) -> Loaded:
    """Read a bundle directory or zip into {relative key: bytes}, last write wins.

    Nothing is decoded here and nothing is followed: symlinks, absolute members,
    `..` members, encrypted members and oversized members are recorded as unsafe and
    left out. A repeated name is recorded as a duplicate and the *last* copy kept --
    which is what a zip reader would hand back anyway -- so the caller can report the
    overwrite instead of silently verifying the survivor.
    """
    root = Path(path).expanduser()
    loaded = Loaded(path=root)
    if root.is_dir():
        loaded.kind = "directory"
        seen: dict[str, str] = {}
        total = 0
        for item in sorted(root.rglob("*")):
            key = item.relative_to(root).as_posix()
            if item.is_symlink():
                loaded.unsafe.append((key, "symbolic link"))
                continue
            if not item.is_file():
                continue
            size = item.stat().st_size
            if size > MAX_ENTRY_BYTES:
                loaded.unsafe.append((key, f"{size} bytes is over the {MAX_ENTRY_BYTES}-byte cap"))
                continue
            total += size
            if total > MAX_TOTAL_BYTES:
                loaded.unsafe.append((key, f"bundle exceeds {MAX_TOTAL_BYTES} bytes"))
                break
            # A directory cannot hold one path twice, but it can hold two names that
            # one extraction to a case-insensitive filesystem would collapse into one:
            # the same overwrite, arriving later and on someone else's machine.
            folded = key.lower()
            if folded in seen:
                loaded.duplicates.append((key, f"collides with {seen[folded]!r} case-insensitively"))
                continue
            seen[folded] = key
            loaded.entries[key] = item.read_bytes()
        return loaded

    if root.is_file() and zipfile.is_zipfile(root):
        loaded.kind = "zip"
        total = 0
        with zipfile.ZipFile(root) as archive:
            for info in archive.infolist():
                if info.is_dir():
                    continue
                name = info.filename
                reason = _unsafe_reason(name)
                if reason:
                    loaded.unsafe.append((name, reason))
                    continue
                if (info.external_attr >> 16) & 0o170000 == 0o120000:
                    loaded.unsafe.append((name, "symbolic link"))
                    continue
                if info.flag_bits & 0x1:
                    loaded.unsafe.append((name, "encrypted member"))
                    continue
                if info.file_size > MAX_ENTRY_BYTES:
                    loaded.unsafe.append((name, f"{info.file_size} bytes is over the {MAX_ENTRY_BYTES}-byte cap"))
                    continue
                total += info.file_size
                if total > MAX_TOTAL_BYTES:
                    loaded.unsafe.append((name, f"bundle exceeds {MAX_TOTAL_BYTES} bytes"))
                    break
                if name in loaded.entries:
                    loaded.duplicates.append((name, "appears more than once in the archive"))
                # Read through the ZipInfo, not by name: read(name) returns the last
                # copy for both entries and hides the overwrite.
                loaded.entries[name] = archive.read(info)
        return loaded

    return loaded


# --------------------------------------------------------------------------- helpers


class _Unreadable(Exception):
    """A document that is not JSON at all."""


def _loads(data: bytes) -> tuple[object, list[str]]:
    """Parse JSON bytes, reporting keys that appear twice in one object.

    `json.loads` keeps the last of a repeated key without saying so, and every
    canonical-JSON digest is then computed over the survivor: two readers that
    disagree about which one wins disagree about the digest. Since the whole bundle is
    untrusted input, the repetition is reported rather than resolved silently.
    """
    duplicates: list[str] = []

    def hook(pairs: list[tuple[str, object]]) -> dict:
        seen: set[str] = set()
        for key, _ in pairs:
            if key in seen:
                duplicates.append(key)
            seen.add(key)
        return dict(pairs)

    try:
        return json.loads(data.decode("utf-8"), object_pairs_hook=hook), duplicates
    except (UnicodeDecodeError, json.JSONDecodeError) as error:
        raise _Unreadable(str(error)) from None


def _is_checkpoint_name(name: str) -> bool:
    return name.startswith(CHECKPOINTS_PREFIX) and not name.endswith(SIDECAR_SUFFIX)


def _sort_key(name: str) -> tuple[int, str]:
    """Checkpoint order: the key's sequence, then the name. Never a timestamp."""
    name = str(name)
    try:
        _, seq = checkpoint_module.parse_key(name)
    except checkpoint_module.CheckpointError:
        return (0, name)
    return (seq, name)


# --------------------------------------------------------------------------- verification


def verify_witness_bundle(
    loaded: Loaded,
    *,
    min_checkpoint_seq: int | None = None,
    last_ok_path: str | Path | None = None,
    logs: tuple | None = None,
) -> Result:
    """Check a loaded bundle and say what it is: PASS/FAIL per check, and the RED P0.

    `min_checkpoint_seq` overrides the floor; otherwise it comes from `last_ok.json`
    (in the bundle, or at `last_ok_path`), and never from the checkpoints themselves.
    """
    result = Result(kind=loaded.kind)
    findings = result.findings

    def check(name: str, ok: bool, reason: str = "", *, note: bool = False) -> None:
        status = NOTE if note else (PASS if ok else FAIL)
        result.checks.append(Check(name, status, reason))

    # -- container -------------------------------------------------------
    for name, reason in loaded.unsafe:
        findings.append(Finding("witness_bundle_unsafe_entry", f"{name}: {reason}"))
    for name, reason in loaded.duplicates:
        code = "checkpoint_slot_written_twice" if _is_checkpoint_name(name) else "witness_bundle_duplicate_entry"
        findings.append(Finding(code, f"{name}: {reason}"))
    check(
        "container",
        bool(loaded.kind) and not loaded.unsafe and not loaded.duplicates,
        f"{loaded.kind or 'neither a directory nor a zip'}, {len(loaded.entries)} entries"
        + (f", {len(loaded.duplicates)} duplicate(s)" if loaded.duplicates else "")
        + (f", {len(loaded.unsafe)} unsafe" if loaded.unsafe else ""),
    )
    if not loaded.kind:
        findings.append(Finding("witness_bundle_unreadable", str(loaded.path)))
        return result

    # -- partition -------------------------------------------------------
    checkpoint_names: list[str] = []
    policy: dict | None = None
    lock: dict | None = None
    last_ok_bytes: bytes | None = None
    for name in sorted(loaded.entries):
        if _is_checkpoint_name(name):
            checkpoint_names.append(name)
            continue
        if name.startswith(CHECKPOINTS_PREFIX) and name.endswith(SIDECAR_SUFFIX):
            # The storage's own metadata sidecar: a timestamp and a retention header.
            # It is not part of the body or its digest, and it is not evidence here.
            result.ignored.append(name)
            continue
        if name == POLICY_NAME:
            try:
                document, duplicates = _loads(loaded.entries[name])
            except _Unreadable as error:
                findings.append(Finding("worm_token_overbroad", f"{POLICY_NAME}: {error}"))
            else:
                if isinstance(document, dict):
                    policy = document
                else:
                    findings.append(Finding("worm_token_overbroad", f"{POLICY_NAME}: not a policy object"))
                if duplicates:
                    findings.append(
                        Finding("witness_bundle_duplicate_entry", f"{POLICY_NAME}: repeated key {duplicates[0]!r}")
                    )
            continue
        if name == LOCK_NAME:
            try:
                document, _ = _loads(loaded.entries[name])
            except _Unreadable:
                document = {}
            lock = document if isinstance(document, dict) else {}
            continue
        if name == LAST_OK_NAME:
            last_ok_bytes = loaded.entries[name]
            continue
        result.ignored.append(name)

    # -- checkpoints: schema, slots, chain order --------------------------
    records: list[dict] = []
    families: dict[str, int] = {}
    slots: dict[tuple[str, int], str] = {}
    body_slots: dict[int, str] = {}
    for name in sorted(checkpoint_names, key=_sort_key):
        try:
            key_family, key_seq = checkpoint_module.parse_key(name)
        except checkpoint_module.CheckpointError as error:
            findings.append(Finding("checkpoint_key_invalid", f"{name}: {error}"))
            continue
        families[key_family] = families.get(key_family, 0) + 1
        slot = (key_family, key_seq)
        if slot in slots:
            findings.append(Finding("checkpoint_duplicate_slot", f"#{key_seq}: {slots[slot]} and {name}"))
            continue
        slots[slot] = name

        try:
            body, duplicates = _loads(loaded.entries[name])
        except _Unreadable as error:
            findings.append(Finding("checkpoint_unreadable", f"{name}: {error}"))
            continue
        if duplicates:
            findings.append(Finding("checkpoint_duplicate_json_key", f"{name}: {sorted(set(duplicates))}"))

        schema_errors = checkpoint_module.schema_errors(body)
        if schema_errors:
            shown = "; ".join(schema_errors[:3])
            more = f" (+{len(schema_errors) - 3} more)" if len(schema_errors) > 3 else ""
            findings.append(Finding("checkpoint_schema_invalid", f"{name}: {shown}{more}"))
        try:
            item = checkpoint_module.parse(body)
        except checkpoint_module.CheckpointError as error:
            # parse() re-runs the policy checks the schema cannot express (a device
            # named twice, a negative sequence). Unchainable either way.
            findings.append(Finding("checkpoint_schema_invalid", f"{name}: {error}"))
            continue

        if item.seq != key_seq:
            findings.append(Finding("checkpoint_seq_mismatch", f"{name}: key #{key_seq}, body #{item.seq}"))
        if item.family_hash != key_family:
            findings.append(Finding("checkpoint_family_mismatch", f"{name}: key {key_family}, body {item.family_hash}"))
        if item.seq in body_slots:
            findings.append(Finding("checkpoint_duplicate_slot", f"body #{item.seq}: {body_slots[item.seq]} and {name}"))
        body_slots[item.seq] = name
        records.append(
            {
                "name": name,
                "seq": item.seq,
                "body": body,
                "digest": item.checkpoint_sha256,
            }
        )

    if families:
        result.family = sorted(families, key=lambda family: (-families[family], family))[0]
        if len(families) > 1:
            findings.append(Finding("checkpoint_family_mismatch", f"keys name {sorted(families)}"))
    records.sort(key=lambda record: (record["seq"], record["name"]))
    result.checkpoints = len(records)
    if records:
        result.lowest = records[0]["seq"]
        result.highest = records[-1]["seq"]

    if not records:
        # Fail closed: an empty list is not "nothing to check".
        findings.append(Finding("empty_witness_checkpoints"))
    check(
        "checkpoints",
        bool(records),
        f"{len(records)} object(s)" + (f", slots #{result.lowest}-#{result.highest}" if records else ""),
    )

    schema_codes = ("checkpoint_schema_invalid", "checkpoint_unreadable", "checkpoint_duplicate_json_key", "checkpoint_key_invalid")
    schema_bad = [finding for finding in findings if finding.code in schema_codes]
    check(
        "schema",
        bool(records) and not schema_bad,
        f"{len(records)}/{len(checkpoint_names)} object(s) conform to the contract's checkpoint schema"
        if checkpoint_names
        else "no checkpoint objects",
    )

    # -- chain: links, genesis, audit, devices ---------------------------
    mark = len(findings)
    previous: dict | None = None
    for record in records:
        body = record["body"]
        if previous is None:
            if record["seq"] == 1 and body.get("prev_checkpoint_sha256") != canonical.zero_hash():
                findings.append(Finding("genesis_mismatch", f"{record['name']}: prev is not 64 zeroes"))
            previous = record
            continue
        if record["seq"] != previous["seq"] + 1:
            findings.append(Finding("checkpoint_gap", f"#{previous['seq']} -> #{record['seq']}"))
        if body.get("prev_checkpoint_sha256") != previous["digest"]:
            findings.append(
                Finding(
                    "checkpoint_fork",
                    f"{record['name']} links {str(body.get('prev_checkpoint_sha256'))[:16]}… "
                    f"but {previous['name']} hashes to {previous['digest'][:16]}…",
                )
            )
        previous = record

    link_codes = ("checkpoint_gap", "checkpoint_fork", "genesis_mismatch")
    link_bad = sorted({finding.code for finding in findings[mark:] if finding.code in link_codes})
    check(
        "chain",
        not link_bad,
        f"links intact from #{records[0]['seq']}" if not link_bad and records else (", ".join(link_bad) or "no checkpoints"),
    )

    mark = len(findings)
    for previous, record in zip(records, records[1:]):
        before, after = previous["body"], record["body"]
        if int(after.get("audit_seq") or 0) < int(before.get("audit_seq") or 0):
            findings.append(Finding("audit_fork", f"audit_seq {before.get('audit_seq')} -> {after.get('audit_seq')}"))
        elif int(after.get("audit_seq") or 0) == int(before.get("audit_seq") or 0) and after.get(
            "audit_head_hash"
        ) != before.get("audit_head_hash"):
            findings.append(Finding("audit_fork", f"audit head changed without growth at #{record['seq']}"))
    audit_bad = [finding for finding in findings[mark:] if finding.code == "audit_fork"]
    check("audit", not audit_bad, "audit sequence monotonic" if not audit_bad else audit_bad[0].detail)

    mark = len(findings)
    last_heads: dict[str, tuple[int, object]] = {}
    for record in records:
        for head in record["body"].get("device_batch_heads") or []:
            if not isinstance(head, dict):
                continue
            device = str(head.get("device_id_sha256"))
            position = (int(head.get("last_sync_seq") or 0), head.get("last_batch_sha256"))
            known = last_heads.get(device)
            if known is not None:
                if position[0] < known[0]:
                    findings.append(Finding("device_rollback", f"{device[:12]}… {known[0]} -> {position[0]}"))
                elif position[0] == known[0] and position[1] != known[1]:
                    findings.append(Finding("device_fork", f"{device[:12]}… at local_seq {position[0]}"))
            last_heads[device] = position
    device_bad = [finding for finding in findings[mark:] if finding.code in ("device_rollback", "device_fork")]
    check(
        "devices",
        not device_bad,
        "device heads never went backwards" if not device_bad else device_bad[0].detail,
    )

    # -- the parent's heartbeat, and the floor it supplies ----------------
    declared_state = ""
    declared_seq: int | None = None
    declared_sha = ""
    last_ok: dict | None = None
    if last_ok_path is not None:
        try:
            raw = Path(last_ok_path).expanduser().read_bytes()
        except OSError as error:
            findings.append(Finding("last_ok_unreadable", f"{last_ok_path}: {error}"))
            raw = None
        if raw is not None:
            try:
                document, _ = _loads(raw)
            except _Unreadable as error:
                findings.append(Finding("last_ok_unreadable", f"{last_ok_path}: {error}"))
            else:
                if isinstance(document, dict):
                    last_ok = document
                else:
                    findings.append(Finding("last_ok_unreadable", f"{last_ok_path}: not an object"))
    elif last_ok_bytes is not None:
        try:
            document, _ = _loads(last_ok_bytes)
        except _Unreadable as error:
            findings.append(Finding("last_ok_unreadable", f"{LAST_OK_NAME}: {error}"))
        else:
            if isinstance(document, dict):
                last_ok = document
            else:
                findings.append(Finding("last_ok_unreadable", f"{LAST_OK_NAME}: not an object"))
    else:
        findings.append(Finding("last_ok_missing"))

    if last_ok is not None:
        if last_ok.get("v") != 1:
            findings.append(Finding("last_ok_unreadable", f"v is {last_ok.get('v')!r}, not 1"))
        if last_ok.get("origin") != "parent":
            findings.append(Finding("last_ok_origin_not_parent", str(last_ok.get("origin"))))
        declared_state = str(last_ok.get("state") or "")
        if declared_state not in ("green", "amber", "red"):
            findings.append(Finding("last_ok_state_unknown", declared_state or "absent"))
        sequence = last_ok.get("latest_checkpoint_seq")
        declared_seq = sequence if isinstance(sequence, int) and not isinstance(sequence, bool) else None
        declared_sha = str(last_ok.get("latest_checkpoint_sha256") or "")

    floor = min_checkpoint_seq if min_checkpoint_seq is not None else declared_seq
    mark = len(findings)
    if records:
        if result.lowest > 1:
            if floor is None:
                findings.append(Finding("truncated_chain", f"starts at #{result.lowest} with no out-of-band floor"))
            elif result.lowest > floor + 1:
                findings.append(Finding("unexplained_truncation", f"starts at #{result.lowest} but floor is #{floor}"))
    if records and floor is not None:
        if result.highest < floor:
            findings.append(Finding("below_floor", f"highest #{result.highest} < floor #{floor}"))
        if result.lowest == floor + 1 and declared_sha:
            oldest = records[0]
            if oldest["body"].get("prev_checkpoint_sha256") != declared_sha:
                findings.append(
                    Finding(
                        "checkpoint_fork",
                        f"#{oldest['seq']} does not continue the parent's head {declared_sha[:16]}…",
                    )
                )
        if declared_sha and floor in body_slots:
            at_floor = next(record for record in records if record["seq"] == floor)
            if at_floor["digest"] != declared_sha:
                findings.append(
                    Finding(
                        "last_ok_checkpoint_sha_mismatch",
                        f"#{floor}: heartbeat {declared_sha[:16]}… vs object {at_floor['digest'][:16]}…",
                    )
                )
    floor_bad = [finding for finding in findings[mark:] if finding.code in ("below_floor", "truncated_chain", "unexplained_truncation", "last_ok_checkpoint_sha_mismatch")]
    check(
        "floor",
        not floor_bad,
        (f"last_ok #{floor}; bundle #{result.lowest}-#{result.highest}" if floor is not None else "no out-of-band floor was supplied")
        + (f"; {floor_bad[0].code}: {floor_bad[0].detail}" if floor_bad else ""),
    )

    # -- the write token's authority -------------------------------------
    if result.family:
        token_findings = worm_store.check_write_scope(policy, result.family)
    else:
        token_findings = ("no checkpoint names a family, so the token cannot be judged",)
    for detail in token_findings:
        findings.append(Finding("worm_token_overbroad", detail))
    check(
        "token-scope",
        not token_findings,
        "scoped to checkpoints/<family>/ and backups/<family>/" if not token_findings else "; ".join(token_findings),
    )

    # -- Object Lock posture, when the bundle carries it -----------------
    if lock is not None:
        lock_problems: list[str] = []
        if str(lock.get("mode") or "") != "COMPLIANCE":
            lock_problems.append(f"lock_mode_{lock.get('mode') or 'absent'}")
        days = lock.get("retain_days")
        if not isinstance(days, int) or isinstance(days, bool) or days < MIN_RETENTION_DAYS:
            lock_problems.append(f"retention_{days}_below_{MIN_RETENTION_DAYS}_days")
        for problem in lock_problems:
            findings.append(Finding("worm_lock_unverified", problem))
        check(
            "lock",
            not lock_problems,
            f"COMPLIANCE, {days} days" if not lock_problems else "; ".join(lock_problems),
        )
    else:
        check("lock", True, "no Object Lock record in the bundle; not judged", note=True)

    # -- the checkpoint's own transparency-log entry ---------------------
    pinned = logs if logs is not None else rekor.PINNED_LOGS
    mark = len(findings)
    for record in records:
        entry = record["body"].get("rekor_entry")
        if not isinstance(entry, dict):
            continue
        verdict = rekor.verify_entry_set(entry, pinned)
        if not verdict.ok:
            findings.append(Finding("rekor_set_invalid", f"{record['name']}: {verdict.reason}"))
            continue
        try:
            anchored = rekor.artifact_digest(entry)
        except rekor.RekorError as error:
            findings.append(Finding("rekor_set_invalid", f"{record['name']}: {error}"))
            continue
        if anchored != record["digest"]:
            findings.append(
                Finding(
                    "rekor_digest_mismatch",
                    f"{record['name']}: entry {anchored[:16]}… vs object {record['digest'][:16]}…",
                )
            )
    rekor_bad = [finding for finding in findings[mark:] if finding.code.startswith("rekor_")]
    check(
        "rekor-entries",
        not rekor_bad,
        "no embedded entry to check"
        if not any(isinstance(record["body"].get("rekor_entry"), dict) for record in records)
        else (rekor_bad[0].detail if rekor_bad else "every embedded entry verifies and names its checkpoint"),
    )

    # -- RED P0, recomputed and compared with the declaration ------------
    severity = result.severity
    reasons: set[str] = {RED_REASONS[finding.code] for finding in findings if finding.code in RED_REASONS}
    newest = records[-1] if records else None
    if newest is not None:
        if newest["body"].get("emergency_stop_devices"):
            reasons.add("EMERGENCY_STOP_COLLECTION")
        trailing = 0
        for record in reversed(records):
            if str(record["body"].get("rekor_status") or "anchored") == "pending_retry":
                trailing += 1
            else:
                break
        if trailing > 6:
            reasons.add("REKOR_PENDING_RETRY_EXCEEDED")
    severity.reasons = sorted(reasons)
    severity.recomputed = "RED" if severity.reasons else "GREEN"
    severity.declared = declared_state
    if declared_state not in ("green", "amber", "red"):
        severity.confirmed = False
        # Not a second failure: the missing or unusable declaration is already a finding
        # (`last_ok_missing`, `last_ok_state_unknown`), and repeating it here would make one
        # defect look like two.
        check(
            "red-p0",
            True,
            f"no usable declaration (got {declared_state or 'nothing'}) to confirm the recomputed severity against",
            note=True,
        )
    elif severity.recomputed == "RED":
        severity.confirmed = declared_state == "red"
        check(
            "red-p0",
            severity.confirmed,
            f"recomputed RED ({', '.join(severity.reasons)}) and last_ok declares {declared_state}"
            if severity.confirmed
            else f"recomputed RED ({', '.join(severity.reasons)}) but last_ok declares {declared_state}",
        )
    elif declared_state == "red":
        # Cannot be refuted offline: the RED may be silence or a clock this bundle does
        # not carry. Saying "wrong" here would be the verifier guessing.
        severity.confirmed = True
        check(
            "red-p0",
            True,
            "last_ok declares RED; no RED condition is recomputable offline, so it is not refuted",
            note=True,
        )
    else:
        severity.confirmed = True
        check("red-p0", True, f"recomputed GREEN; last_ok declares {declared_state}")

    check("unjudged", True, "; ".join(UNJUDGED_OFFLINE), note=True)
    if result.ignored:
        check("extras", True, f"not judged: {', '.join(sorted(result.ignored))}", note=True)
    return result
