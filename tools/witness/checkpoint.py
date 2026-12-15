#!/usr/bin/env python3
"""The WORM object contract: `checkpoints/<family_hash>/chk_<012d_seq>.json`.

One object per hourly checkpoint, written by the server and never rewritten, read by two
unrelated parties: the parent's dead-man monitor (which watches for silence and forks) and
the offline verifier (which proves to a court or a mediator what the record looked like).

Three properties the shape exists to give them:

* **A key you can order without trusting anybody.** `chk_<012d>` is zero-padded decimal, so
  a plain lexicographic listing is chronological and a server-authored timestamp — which a
  compromised host can choose freely — is not part of the ordering (`R10-10`).
* **A body whose bytes have one spelling.** Everything is hashed through RFC 8785
  (`canonical.py`), so `prev_checkpoint_sha256` means the same thing on the phone, in the
  monitor and in a browser.
* **Zero PII.** Families and devices appear only as salted SHA-256 digests, and event
  volumes as counts. There is no name, no package, no diary text and no raw UUID, because
  this object leaves the host and lands in a bucket the maintainer cannot delete from but
  a court could subpoena.

The body is validated rather than trusted: a monitor that crashes on a malformed object is
a monitor an attacker can silence by writing one bad object.
"""

from __future__ import annotations

import datetime as dt
import re
from dataclasses import dataclass
from typing import Protocol

from canonical import canonical_sha256, is_sha256_hex, zero_hash

KEY_PATTERN = re.compile(r"^checkpoints/(?P<family>[0-9a-f]{16,64})/chk_(?P<seq>\d{12,})\.json$")
DAY_PATTERN = re.compile(r"^\d{4}-\d{2}-\d{2}$")

REQUIRED_FIELDS = (
    "v",
    "family_id_sha256",
    "checkpoint_seq",
    "prev_checkpoint_sha256",
    "audit_seq",
    "audit_head_hash",
    "device_batch_heads",
    "anchored_at",
)


class ObjectMetaLike(Protocol):
    """What a store says about the object it handed over. Not part of the digest."""

    key: str
    size: int
    last_modified: dt.datetime
    retention_mode: str | None
    retain_until: dt.datetime | None
    source: str


class CheckpointError(Exception):
    """An object that does not satisfy the contract."""


@dataclass(frozen=True)
class BatchHead:
    device_id_sha256: str
    last_sync_seq: int
    last_batch_sha256: str


@dataclass
class Checkpoint:
    """A parsed, validated checkpoint body plus the digest of its own bytes.

    `last_modified` and `meta` are filled in by whoever read the object out of the store.
    They are not part of the body, so they are not part of the digest: the storage's own
    timestamp is evidence *about* the object, never a claim the object makes.
    """

    body: dict
    checkpoint_sha256: str
    last_modified: dt.datetime | None = None
    meta: ObjectMetaLike | None = None

    @property
    def seq(self) -> int:
        return int(self.body["checkpoint_seq"])

    @property
    def family_hash(self) -> str:
        return str(self.body["family_id_sha256"])

    @property
    def prev_sha256(self) -> str:
        return str(self.body["prev_checkpoint_sha256"])

    @property
    def audit_seq(self) -> int:
        return int(self.body["audit_seq"])

    @property
    def audit_head_hash(self) -> str:
        return str(self.body["audit_head_hash"])

    @property
    def anchored_at(self) -> str:
        return str(self.body["anchored_at"])

    @property
    def rekor_status(self) -> str:
        return str(self.body.get("rekor_status") or "anchored")

    @property
    def rekor_log_index(self) -> int | None:
        value = self.body.get("rekor_log_index")
        return value if isinstance(value, int) else None

    @property
    def rekor_entry_uuid(self) -> str | None:
        value = self.body.get("rekor_entry_uuid")
        return value if isinstance(value, str) else None

    @property
    def device_heads(self) -> dict[str, BatchHead]:
        heads: dict[str, BatchHead] = {}
        for raw in self.body.get("device_batch_heads") or []:
            if not isinstance(raw, dict):
                raise CheckpointError("device_batch_heads entry is not an object")
            heads[str(raw["device_id_sha256"])] = BatchHead(
                device_id_sha256=str(raw["device_id_sha256"]),
                last_sync_seq=int(raw["last_sync_seq"]),
                last_batch_sha256=str(raw["last_batch_sha256"]),
            )
        return heads

    @property
    def daily_counts(self) -> dict[str, int]:
        """UTC day -> event count, when the writer recorded them (`R6-03`)."""
        counts: dict[str, int] = {}
        for raw in self.body.get("daily_counts") or []:
            if not isinstance(raw, dict):
                raise CheckpointError("daily_counts entry is not an object")
            day = str(raw.get("day"))
            if not DAY_PATTERN.match(day):
                raise CheckpointError(f"daily_counts day {day!r} is not YYYY-MM-DD")
            counts[day] = int(raw.get("events", 0))
        return counts

    @property
    def emergency_stop_devices(self) -> tuple[str, ...]:
        return tuple(str(item) for item in self.body.get("emergency_stop_devices") or [])

    @property
    def unembedded_event_count(self) -> int:
        """How far behind the derived vector index was when this checkpoint was taken."""
        value = self.body.get("unembedded_event_count", 0)
        if not isinstance(value, int) or isinstance(value, bool) or value < 0:
            raise CheckpointError("unembedded_event_count must be a non-negative integer")
        return value


def key_for(family_hash: str, seq: int) -> str:
    """`checkpoints/<family>/chk_<012d>.json` — the only key shape this tree writes."""
    if not isinstance(seq, int) or seq < 1:
        raise CheckpointError("checkpoint sequence must be a positive integer")
    if not re.fullmatch(r"[0-9a-f]{16,64}", family_hash):
        raise CheckpointError("family hash must be lower-case hex")
    return f"checkpoints/{family_hash}/chk_{seq:012d}.json"


def parse_key(key: str) -> tuple[str, int]:
    match = KEY_PATTERN.match(key)
    if not match:
        raise CheckpointError(f"{key!r} is not a checkpoint key")
    return match.group("family"), int(match.group("seq"))


def validate_body(body: object) -> dict:
    """Check every field the readers rely on, and refuse rather than guess."""
    if not isinstance(body, dict):
        raise CheckpointError("checkpoint body is not an object")
    for field_name in REQUIRED_FIELDS:
        if field_name not in body:
            raise CheckpointError(f"checkpoint body is missing {field_name}")
    if body["v"] != 2:
        raise CheckpointError(f"unsupported checkpoint version {body['v']!r}")
    if not isinstance(body["checkpoint_seq"], int) or body["checkpoint_seq"] < 1:
        raise CheckpointError("checkpoint_seq must be a positive integer")
    if not isinstance(body["audit_seq"], int) or body["audit_seq"] < 0:
        raise CheckpointError("audit_seq must be a non-negative integer")
    for field_name in ("family_id_sha256",):
        if not isinstance(body[field_name], str) or not body[field_name]:
            raise CheckpointError(f"{field_name} must be a non-empty string")
    for field_name in ("prev_checkpoint_sha256", "audit_head_hash"):
        if not is_sha256_hex(body[field_name]):
            raise CheckpointError(f"{field_name} is not a sha256 hex digest")
    heads = body["device_batch_heads"]
    if not isinstance(heads, list):
        raise CheckpointError("device_batch_heads must be an array")
    seen: set[str] = set()
    for raw in heads:
        if not isinstance(raw, dict):
            raise CheckpointError("device_batch_heads entry is not an object")
        for field_name in ("device_id_sha256", "last_sync_seq", "last_batch_sha256"):
            if field_name not in raw:
                raise CheckpointError(f"device head is missing {field_name}")
        if not isinstance(raw["last_sync_seq"], int) or raw["last_sync_seq"] < 0:
            raise CheckpointError("last_sync_seq must be a non-negative integer")
        if not is_sha256_hex(raw["last_batch_sha256"]):
            raise CheckpointError("last_batch_sha256 is not a sha256 hex digest")
        if raw["device_id_sha256"] in seen:
            raise CheckpointError("device_batch_heads names a device twice")
        seen.add(raw["device_id_sha256"])
    if not isinstance(body["anchored_at"], str) or not body["anchored_at"]:
        raise CheckpointError("anchored_at must be a string")
    return body


def parse(body: object) -> Checkpoint:
    """Validate a body and compute the digest the next checkpoint links to."""
    validated = validate_body(body)
    return Checkpoint(body=validated, checkpoint_sha256=canonical_sha256(validated))


def genesis_body(family_hash: str, audit_seq: int, audit_head_hash: str, anchored_at: str) -> dict:
    """The first checkpoint: it points at sixty-four zeroes and at nothing else.

    A chain whose first object is missing can be rebuilt by whoever holds the last one, so
    the verifier refuses a bundle that claims to start later than it does (`R9-VF-01`) — and
    this is the object that lets it be honest about where the chain begins.
    """
    return {
        "v": 2,
        "family_id_sha256": family_hash,
        "checkpoint_seq": 1,
        "prev_checkpoint_sha256": zero_hash(),
        "audit_seq": audit_seq,
        "audit_head_hash": audit_head_hash,
        "device_chains_merkle_root": zero_hash(),
        "device_batch_heads": [],
        "latest_policy_sha256": zero_hash(),
        "rekor_status": "pending_retry",
        "rekor_log_index": None,
        "rekor_entry_uuid": None,
        "anchored_at": anchored_at,
    }
