"""Shared field tables for the witnessing contract document and its drift test.

`docs/specs/KB-S0-5A2-contract.md` is the normative document; this module is the
machine-readable half of it. Every table here is asserted against the shipped code by
`tools/witness/test_witnessing_contract.py`, so a check that is renamed, dropped or
re-severitied in the implementation fails the document's own gate instead of quietly
making the document wrong.
"""

from __future__ import annotations

# --------------------------------------------------------------------------- checkpoint body

#: Fields the readers require (tools/witness/checkpoint.py REQUIRED_FIELDS), in order.
CHECKPOINT_REQUIRED_FIELDS = (
    "v",
    "family_id_sha256",
    "checkpoint_seq",
    "prev_checkpoint_sha256",
    "audit_seq",
    "audit_head_hash",
    "device_batch_heads",
    "anchored_at",
)

#: Fields the writer emits and the readers consume when present, with their type and meaning.
CHECKPOINT_OPTIONAL_FIELDS = {
    "device_chains_merkle_root": ("sha256-hex", "root over the per-device chain heads"),
    "latest_policy_sha256": ("sha256-hex", "digest of the newest signed policy revision"),
    "rekor_status": ("enum:anchored|pending_retry", "whether a public anchor succeeded for these bytes"),
    "rekor_log_index": ("integer|null", "pointer into the transparency log, not evidence"),
    "rekor_entry_uuid": ("string|null", "the log's own identifier for the entry, not evidence"),
    "daily_counts": ("array of {day: YYYY-MM-DD, events: int >= 0}", "per-UTC-day event counts (R6-03)"),
    "membership_set_sha256": ("sha256-hex", "salted digest of the active membership set"),
    "emergency_stop_devices": ("array of sha256-hex", "devices whose collection is stopped"),
    "retired_device_ids": ("array of sha256-hex", "devices a parent retired; exempt from the disappearance check"),
    "unembedded_event_count": ("integer >= 0", "how far the derived vector index was behind"),
}

#: Checkpoint version this contract describes.
CHECKPOINT_VERSION = 2

#: Key shape: `checkpoints/<family_id_sha256>/chk_<012d checkpoint_seq>.json`.
KEY_PATTERN = r"^checkpoints/(?P<family>[0-9a-f]{16,64})/chk_(?P<seq>\d{12,})\.json$"

# --------------------------------------------------------------------------- monitor checks

GREEN = "GREEN"
AMBER = "AMBER"
RED = "RED"

#: (code, severity, trigger). Severity AMBER is exit 0 and respects quiet hours; RED is exit 1
#: and is always delivered. `MONITOR_CANNOT_RUN` is the one AMBER code that is always
#: delivered and the only one that produces exit 3.
MONITOR_CHECKS = (
    ("WITNESS_STARTING", AMBER, "no checkpoint object has ever been read and the monitor has been running < 24h"),
    ("WITNESS_NEVER_STARTED", RED, "no checkpoint object has ever been read and the monitor has been running >= 24h"),
    ("WITNESS_SILENT", AMBER, "newest object's storage timestamp is >= 3h and < 12h old"),
    ("WITNESS_SILENT", AMBER, "newest object's storage timestamp is >= 12h and < 24h old"),
    ("WITNESS_SILENT", RED, "newest object's storage timestamp is >= 24h old"),
    ("WITNESS_RESTORED", AMBER, "objects are fresh again after a WITNESS_SILENT stage and the chain has no gap across the pause"),
    ("CHECKPOINT_FUTURE_DATED", RED, "a checkpoint's anchored_at exceeds its storage timestamp by more than 15 minutes"),
    ("CHECKPOINT_GAP_OR_FORK", RED, "checkpoint_seq skips within the window, prev_checkpoint_sha256 does not equal the previous body's digest, an already-seen checkpoint changed contents, the window does not continue the recorded head, or objects are missing between the recorded head and the oldest object"),
    ("CHECKPOINT_REGRESSION", RED, "the newest checkpoint_seq is below the sequence already recorded in state"),
    ("AUDIT_HISTORY_FORK_DETECTED", RED, "audit_seq decreased (within the window or against state), or held while audit_head_hash changed"),
    ("DEVICE_BATCH_ROLLBACK_OR_FORK", RED, "a device's last_sync_seq decreased, or held with a different last_batch_sha256"),
    ("DEVICE_DISAPPEARED_FROM_WITNESS", RED, "a device in state's active set is absent from the newest checkpoint and is not in retired_device_ids"),
    ("EMERGENCY_STOP_COLLECTION", RED, "the newest checkpoint's emergency_stop_devices is non-empty"),
    ("MEMBERSHIP_SET_CHANGED", RED, "membership_set_sha256 differs from the value in state"),
    ("REKOR_PENDING_RETRY_EXCEEDED", RED, "rekor_status = pending_retry for > 6 consecutive checkpoints or >= 12h"),
    ("REKOR_DIGEST_MISMATCH", RED, "an embedded Rekor entry's SET fails, or the entry names a different artifact digest"),
    ("REKOR_UPSTREAM_UNREACHABLE", AMBER, "the transparency log probe returned 5xx/429/timeout/unparseable"),
    ("WORM_LOCK_UNVERIFIED", RED, "bucket Object Lock is absent, GOVERNANCE mode, shorter than 90 days, or shorter than --retention-days"),
    ("WORM_OBJECT_RETENTION_MISSING", RED, "the newest S3 object carries no COMPLIANCE retention metadata"),
    ("WORM_OBJECT_RETENTION_EXPIRED", RED, "the newest S3 object's retain_until is in the past"),
    ("WORM_TOKEN_OVERBROAD", RED, "the bucket policy is unreadable, empty, or allows a destructive action or a write outside checkpoints/<family>/ and backups/<family>/"),
    ("MONITOR_CANNOT_RUN", AMBER, "the store or the state file could not be read: exit 3, state untouched, last_ok.json rewritten as unknown"),
    ("MONITOR_NOTIFY_FAILED", AMBER, "an alert could not be delivered to the configured sink"),
    ("WITNESS_WEEKLY_ALL_CLEAR", GREEN, "Sunday at the weekly hour, nothing else to say, and no all-clear in the last six days: one calm message"),
)

#: Every code the monitor can emit, for the drift test.
MONITOR_CODES = tuple(sorted({code for code, _, _ in MONITOR_CHECKS}))

# --------------------------------------------------------------------------- exit codes

EXIT_OK = 0
EXIT_RED = 1
EXIT_CANNOT_RUN = 3

# --------------------------------------------------------------------------- token scope

#: The only two prefixes a server-side write token may touch.
ALLOWED_WRITE_PREFIXES = ("checkpoints/{family_hash}/", "backups/{family_hash}/")

#: Actions that make a write policy a history-rewriting policy rather than an appending one.
DESTRUCTIVE_ACTIONS = (
    "s3:DeleteObject",
    "s3:DeleteObjectVersion",
    "s3:DeleteObjectTagging",
    "s3:PutObjectAcl",
    "s3:PutObjectVersionAcl",
    "s3:PutObjectTagging",
    "s3:PutBucketPolicy",
    "s3:PutBucketObjectLockConfiguration",
    "s3:PutBucketVersioning",
    "s3:PutLifecycleConfiguration",
    "s3:BypassGovernanceRetention",
    "s3:*",
    "*",
)

# --------------------------------------------------------------------------- verifier rules

#: (code, meaning) for the bundle verifier, shared by both implementations.
VERIFIER_FINDINGS = (
    ("bundle_unreadable", "the file is not a verification bundle object"),
    ("bundle_version_unsupported", "bundle_version is not 1"),
    ("empty_witness_checkpoints", "witness_checkpoints is absent or empty (fail closed)"),
    ("empty_devices", "devices is absent or empty (fail closed)"),
    ("device_unreadable", "a devices[] entry has no string device_id_sha256"),
    ("checkpoint_unreadable", "a witness_checkpoints[] entry has no object"),
    ("checkpoint_digest_mismatch", "checkpoint_sha256 != sha256(JCS(object))"),
    ("checkpoint_seq_mismatch", "the record's checkpoint_seq differs from object.checkpoint_seq"),
    ("checkpoint_gap", "checkpoint_seq is not previous + 1"),
    ("checkpoint_fork", "object.prev_checkpoint_sha256 != the previous object's digest"),
    ("genesis_mismatch", "seq 1 and prev_checkpoint_sha256 != 64 zeroes"),
    ("audit_fork", "audit_seq decreased, or held with a different audit_head_hash"),
    ("truncated_chain", "the chain starts above seq 1 and no out-of-band floor was supplied"),
    ("unexplained_truncation", "the chain starts more than one past the floor"),
    ("below_floor", "the highest checkpoint_seq is below the floor"),
    ("unanchored_bundle", "no rekor_anchors[] entry could be read"),
    ("stale_bundle", "now - max(integratedTime) > 3h by default (the log's clock, never anchored_at)"),
    ("rekor_set_invalid", "the entry's SET does not verify against the pinned Sigstore key"),
    ("rekor_digest_mismatch", "the entry attests a different artifact digest than the checkpoint's"),
    ("rekor_entry_unreadable", "the entry is not a readable hashedrekord"),
    ("rekor_index_not_monotonic", "anchored logIndex values are not strictly increasing in bundle order"),
    ("rekor_anchor_unknown_checkpoint", "an anchor names a checkpoint the bundle does not contain"),
    ("proof_unreadable", "a device_sync_proofs[] entry is not an object"),
    ("proof_without_rows", "a proof has no events[] rows naming its proof_id"),
    ("proof_row_count_mismatch", "event_count != the number of rows"),
    ("proof_row_range_mismatch", "local_seq_from/local_seq_to != the first/last row's local_seq"),
    ("proof_rows_mismatch", "rows_sha256 != sha256(JCS(rows sorted by local_seq))"),
    ("local_seq_gap", "a proof's rows skip a local_seq"),
    ("row_device_mismatch", "a row's device_id_sha256 differs from its proof's"),
    ("batch_head_unwitnessed", "a newest-checkpoint device head has no proof at that last_sync_seq"),
    ("batch_head_mismatch", "no proof at that position hashes to the witnessed last_batch_sha256"),
    ("device_rollback", "a device's last_sync_seq decreased between checkpoints"),
    ("device_fork", "a device's last_sync_seq held while last_batch_sha256 changed"),
    ("daily_count_mismatch", "rows recounted for a whole UTC day differ from the checkpoint's daily_counts"),
    ("merge_record_unreadable", "a merge_records[] entry is not an object"),
    ("merge_record_tampered", "a merge record's record_sha256 != sha256 of its own numbers"),
    ("merge_device_unknown", "a merge record names a device the bundle's alias map cannot resolve"),
    ("merge_alias_dangling", "a merge record's absorbed device is not a merged tombstone of its survivor"),
    ("merge_duplicate_count", "duplicate_events != the number of ids in duplicate_event_ids"),
)

VERIFIER_EXIT_VERIFIED = 0
VERIFIER_EXIT_FINDING = 1
VERIFIER_EXIT_UNREADABLE = 3

# --------------------------------------------------------------------------- bundle shape

BUNDLE_VERSION = 1

#: Top-level keys the verifiers read. `summary` is present in real exports and never read.
BUNDLE_KEYS_READ = (
    "bundle_version",
    "exported_at",
    "family",
    "devices",
    "witness_checkpoints",
    "device_sync_proofs",
    "events",
    "rekor_anchors",
    "attestation",
)

#: Keys the server's own export (`rpc_verification_bundle_v1`) uses, mapped to this shape.
#: The exporter is what renames them; the verifiers consume only the right-hand names.
EXPORT_TO_BUNDLE = {
    "witness.checkpoints": "witness_checkpoints",
    "sync_proofs": "device_sync_proofs",
}

#: The observability export (`rpc_verification_bundle_v1`) is a different document, verified by
#: `tools/verify-family-chain.mjs`, and is not this bundle.
FAMILY_CHAIN_BUNDLE_KEYS = (
    "v",
    "kind",
    "generated_at",
    "family",
    "audit",
    "devices",
    "device_chains",
    "sync_proofs",
    "policies",
    "parent_keys",
    "custody",
    "release",
    "witness",
)
