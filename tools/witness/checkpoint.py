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

SHA256_HEX = r"^[0-9a-f]{64}$"
FAMILY_HEX = r"^[0-9a-f]{16,64}$"

#: The contract's own schema for a checkpoint body (KB-S0-5A2-contract.md §2.2), as data.
#: It is deliberately a subset of JSON Schema with a validator written here rather than a
#: dependency: the monitor runs in the parent's account with nothing installed ("install
#: these packages first" is where a watchdog goes to die), and a schema that cannot run
#: where the monitor runs is documentation.
#:
#: `validate_body` above is the monitor's *policy* (what it needs to compare); this is the
#: *contract* (what the object may be at all). They are checked separately because they
#: fail differently: a policy failure means this monitor cannot compare an object, a schema
#: failure means the object is not a checkpoint and the writer has a bug.
CHECKPOINT_SCHEMA = {
    "type": "object",
    "required": list(REQUIRED_FIELDS),
    "properties": {
        "v": {"type": "integer", "const": 2},
        "family_id_sha256": {"type": "string", "pattern": FAMILY_HEX},
        "checkpoint_seq": {"type": "integer", "minimum": 1, "maximum": 999999999999},
        "prev_checkpoint_sha256": {"type": "string", "pattern": SHA256_HEX},
        "audit_seq": {"type": "integer", "minimum": 0},
        "audit_head_hash": {"type": "string", "pattern": SHA256_HEX},
        "device_batch_heads": {
            "type": "array",
            "items": {
                "type": "object",
                "required": ["device_id_sha256", "last_sync_seq", "last_batch_sha256"],
                "properties": {
                    "device_id_sha256": {"type": "string", "pattern": FAMILY_HEX},
                    "last_sync_seq": {"type": "integer", "minimum": 0},
                    "last_batch_sha256": {"type": "string", "pattern": SHA256_HEX},
                },
            },
        },
        "anchored_at": {"type": "string", "pattern": r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$"},
        "device_chains_merkle_root": {"type": "string", "pattern": SHA256_HEX},
        "latest_policy_sha256": {"type": "string", "pattern": SHA256_HEX},
        "rekor_status": {"type": "string", "enum": ["anchored", "pending_retry"]},
        "rekor_log_index": {"type": ["integer", "null"]},
        "rekor_entry_uuid": {"type": ["string", "null"]},
        "daily_counts": {
            "type": "array",
            "items": {
                "type": "object",
                "required": ["day", "events"],
                "properties": {
                    "day": {"type": "string", "pattern": "^\\d{4}-\\d{2}-\\d{2}$"},
                    "events": {"type": "integer", "minimum": 0},
                },
            },
        },
        "membership_set_sha256": {"type": "string", "pattern": SHA256_HEX},
        "emergency_stop_devices": {"type": "array", "items": {"type": "string", "pattern": FAMILY_HEX}},
        "retired_device_ids": {"type": "array", "items": {"type": "string", "pattern": FAMILY_HEX}},
        "unembedded_event_count": {"type": "integer", "minimum": 0},
    },
}

_TYPE_NAMES = {
    "object": dict,
    "array": list,
    "string": str,
    "integer": int,
    "null": type(None),
}


def _type_matches(value: object, name: str) -> bool:
    if name == "integer":
        return isinstance(value, int) and not isinstance(value, bool)
    expected = _TYPE_NAMES[name]
    return isinstance(value, expected)


def _schema_errors(value: object, schema: dict, path: str) -> list[str]:
    errors: list[str] = []
    expected = schema.get("type")
    if expected is not None:
        names = expected if isinstance(expected, list) else [expected]
        if not any(_type_matches(value, name) for name in names):
            return [f"{path}: expected {'|'.join(names)}, got {type(value).__name__}"]
    if "const" in schema and value != schema["const"]:
        errors.append(f"{path}: must be {schema['const']!r}, got {value!r}")
    if "enum" in schema and value not in schema["enum"]:
        errors.append(f"{path}: must be one of {schema['enum']!r}, got {value!r}")
    if isinstance(value, str) and "pattern" in schema and not re.search(schema["pattern"], value):
        errors.append(f"{path}: {value!r} does not match {schema['pattern']}")
    if isinstance(value, int) and not isinstance(value, bool):
        if "minimum" in schema and value < schema["minimum"]:
            errors.append(f"{path}: {value} is below the minimum {schema['minimum']}")
        if "maximum" in schema and value > schema["maximum"]:
            errors.append(f"{path}: {value} is above the maximum {schema['maximum']}")
    if isinstance(value, dict):
        for name in schema.get("required", ()):
            if name not in value:
                errors.append(f"{path}: missing required field {name!r}")
        for name, sub in (schema.get("properties") or {}).items():
            if name in value:
                errors.extend(_schema_errors(value[name], sub, f"{path}.{name}"))
    if isinstance(value, list) and "items" in schema:
        for index, item in enumerate(value):
            errors.extend(_schema_errors(item, schema["items"], f"{path}[{index}]"))
    return errors


def schema_errors(body: object) -> list[str]:
    """Every way `body` violates the contract's checkpoint schema; empty means it conforms."""
    return _schema_errors(body, CHECKPOINT_SCHEMA, "$")


def validate_schema(body: object) -> dict:
    """Refuse a body that is not a checkpoint at all, naming each violation."""
    errors = schema_errors(body)
    if errors:
        raise CheckpointError("; ".join(errors))
    assert isinstance(body, dict)
    return body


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
