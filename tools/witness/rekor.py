#!/usr/bin/env python3
"""Rekor entries, verified offline: what the public log said about our checkpoint.

The point of anchoring a checkpoint in Sigstore's transparency log is that the log's word
is independently checkable years later, on a machine with no network. That only holds if
the check is a *cryptographic* one — "we fetched the API and it said OK" is a transport
claim, and the whole threat model (`docs/15-threat-model.md`, ADV-7) is about a host that
can lie on the wire.

What is verified, and why each step is load-bearing
---------------------------------------------------

1. **The SET.** Sigstore's Signed Entry Timestamp is an ECDSA-P256 signature by the log
   over the RFC 8785 canonical form of `{body, integratedTime, logID, logIndex}`. Verified
   against a key compiled into this file.
2. **The log ID is the key's own digest.** Rekor derives `logID` as `sha256(SPKI DER)`,
   so pinning the key pins the log: an entry cannot claim to be from the Public Good log
   while being signed by some other deployment's key. Checked by recomputing it.
3. **The digest inside the entry is our checkpoint's digest.** A valid SET over *some*
   hashedrekord says the log saw *an* artifact. `hashedrekord.spec.data.hash.value` is the
   artifact digest, so requiring it to equal `sha256(canonical(checkpoint))` is what makes
   the entry evidence about this checkpoint rather than evidence in general.
4. **The inclusion proof, when one is present.** RFC 6962 §2.1.1: leaf `0x00`, node `0x01`,
   largest-power-of-two split. A proof that does not recompute the tree's root hash is a
   refusal, not a warning.

The pinned key below is Sigstore's Public Good instance key, fetched from
`https://rekor.sigstore.dev/api/v1/log/publicKey`. Rotation means adding a key with its
`not_before`; it never means loosening the check to "any key that verifies".
"""

from __future__ import annotations

import base64
import hashlib
from dataclasses import dataclass, field

from canonical import canonical_sha256, is_sha256_hex, jcs_bytes
from ecdsa_p256 import parse_public_key, verify as ecdsa_verify

# Fetched 2026-12-13 from https://rekor.sigstore.dev/api/v1/log/publicKey.
PUBLIC_GOOD_PEM = """-----BEGIN PUBLIC KEY-----
MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE2G2Y+2tabdTV5BcGiBIx0a9fAFwr
kBbmLSGtks4L3qX6yYY0zufBnhC8Ur/iy55GhWP/9A/bY2LhC30M9+RYtw==
-----END PUBLIC KEY-----
"""


def _spki_der(pem: str) -> bytes:
    body = "".join(line for line in pem.strip().splitlines() if not line.startswith("-----"))
    return base64.b64decode(body)


@dataclass(frozen=True)
class PinnedLog:
    """One transparency log this tree is willing to believe."""

    label: str
    pem: str
    # Rekor's own rule: logID = sha256(SubjectPublicKeyInfo DER). Recomputed rather than
    # pasted, so a mistyped constant cannot pin the wrong log.
    log_id: str = field(init=False)

    def __post_init__(self) -> None:
        object.__setattr__(self, "log_id", hashlib.sha256(_spki_der(self.pem)).hexdigest())


PINNED_LOGS: tuple[PinnedLog, ...] = (
    PinnedLog("sigstore-public-good", PUBLIC_GOOD_PEM),
)

_PINNED_BY_ID = {log.log_id: log for log in PINNED_LOGS}


class RekorError(Exception):
    """An entry that cannot be read as a Rekor hashedrekord."""


@dataclass
class SetVerdict:
    ok: bool
    log_id: str | None
    log_label: str | None
    reason: str

    def __bool__(self) -> bool:
        return self.ok


def set_payload(entry: dict) -> bytes:
    """The exact bytes Sigstore signed: RFC 8785 over four fields, no more."""
    try:
        payload = {
            "body": entry["body"],
            "integratedTime": entry["integratedTime"],
            "logID": entry["logID"],
            "logIndex": entry["logIndex"],
        }
    except KeyError as missing:  # pragma: no cover - defensive
        raise RekorError(f"entry is missing {missing}") from None
    return jcs_bytes(payload)


def verify_entry_set(entry: dict, logs: tuple[PinnedLog, ...] = PINNED_LOGS) -> SetVerdict:
    """Verify the SET against the pinned keys, and check the log ID derives from the key."""
    log_id = entry.get("logID")
    if not isinstance(log_id, str) or not is_sha256_hex(log_id):
        return SetVerdict(False, None, None, "rekor_log_id_malformed")
    pinned = {log.log_id: log for log in logs}.get(log_id)
    if pinned is None:
        return SetVerdict(False, log_id, None, "rekor_log_not_pinned")
    signature = (entry.get("verification") or {}).get("signedEntryTimestamp")
    if not isinstance(signature, str) or not signature:
        return SetVerdict(False, log_id, pinned.label, "rekor_set_missing")
    try:
        der = base64.b64decode(signature, validate=True)
        key = parse_public_key(pinned.pem)
    except Exception:
        return SetVerdict(False, log_id, pinned.label, "rekor_set_unreadable")
    try:
        message = set_payload(entry)
    except RekorError as error:
        return SetVerdict(False, log_id, pinned.label, str(error))
    if not ecdsa_verify(key, message, der):
        return SetVerdict(False, log_id, pinned.label, "rekor_set_invalid")
    return SetVerdict(True, log_id, pinned.label, "ok")


def entry_body(entry: dict) -> dict:
    """Decode `body` — the artifact statement the log stored — as JSON."""
    raw = entry.get("body")
    if not isinstance(raw, str):
        raise RekorError("entry has no body")
    try:
        decoded = base64.b64decode(raw, validate=True)
    except ValueError as error:
        raise RekorError(f"entry body is not base64: {error}") from None
    import json

    try:
        return json.loads(decoded)
    except json.JSONDecodeError as error:
        raise RekorError(f"entry body is not JSON: {error}") from None


def artifact_digest(entry: dict) -> str:
    """The artifact hash a hashedrekord entry attests, hex, no prefix.

    Only `hashedrekord` is accepted. A DSSE or intoto entry is a valid thing to put in the
    log and the wrong thing to read here: its digest lives somewhere else, and guessing
    where is how a verifier ends up comparing two unrelated values.
    """
    body = entry_body(entry)
    if body.get("kind") != "hashedrekord":
        raise RekorError(f"unsupported rekor kind {body.get('kind')!r}")
    try:
        digest = body["spec"]["data"]["hash"]
    except (KeyError, TypeError):
        raise RekorError("hashedrekord entry has no spec.data.hash") from None
    if digest.get("algorithm") not in (None, "sha256"):
        raise RekorError(f"unsupported digest algorithm {digest.get('algorithm')!r}")
    value = digest.get("value")
    if not isinstance(value, str) or not is_sha256_hex(value.lower()):
        raise RekorError("artifact digest is not a sha256 hex string")
    return value.lower()


def _leaf_hash(leaf: bytes) -> bytes:
    return hashlib.sha256(b"\x00" + leaf).digest()


def _node_hash(left: bytes, right: bytes) -> bytes:
    return hashlib.sha256(b"\x01" + left + right).digest()


def _largest_power_of_two_below(value: int) -> int:
    if value < 2:
        return 0
    power = 1
    while power * 2 < value:
        power *= 2
    return power


def inclusion_root(leaf: bytes, index: int, size: int, proof: list[str]) -> str | None:
    """Recompute the RFC 6962 tree root from an inclusion proof, or None if it cannot be.

    `leaf` is the *payload* (the entry body), and the leaf hash is `0x00 || payload`.
    """
    if index < 0 or size <= 0 or index >= size:
        return None
    try:
        hashes = [bytes.fromhex(item) for item in proof]
    except (TypeError, ValueError):
        return None
    if any(len(item) != 32 for item in hashes):
        return None

    def rebuild(leaf_index: int, tree_size: int, cursor: list[int]) -> bytes | None:
        if tree_size == 1:
            return _leaf_hash(leaf)
        if cursor[0] >= len(hashes):
            return None
        split = _largest_power_of_two_below(tree_size)
        if leaf_index < split:
            left = rebuild(leaf_index, split, cursor)
            if left is None or cursor[0] >= len(hashes):
                return None
            right = hashes[cursor[0]]
            cursor[0] += 1
            return _node_hash(left, right)
        right = rebuild(leaf_index - split, tree_size - split, cursor)
        if right is None or cursor[0] >= len(hashes):
            return None
        left = hashes[cursor[0]]
        cursor[0] += 1
        return _node_hash(left, right)

    root = rebuild(index, size, [0])
    if root is None:
        return None
    return root.hex()


def verify_inclusion(entry: dict, leaf: bytes | None = None) -> tuple[bool, str]:
    """Check the entry's own inclusion proof against the root it carries.

    The root here is the one inside the proof's `checkpoint`; trusting it is only meaningful
    because that checkpoint is separately signed by the log, which is what a signed tree
    head is. When the bundle carries no signed tree head this still catches a proof that was
    assembled against a different tree, which is the failure mode a truncated export
    produces.
    """
    proof = (entry.get("verification") or {}).get("inclusionProof")
    if not isinstance(proof, dict):
        return False, "inclusion_proof_missing"
    leaf_payload = leaf if leaf is not None else base64.b64decode(entry.get("body") or "")
    root_hash = (proof.get("rootHash") or "").lower()
    if not is_sha256_hex(root_hash):
        return False, "inclusion_root_malformed"
    log_index = proof.get("logIndex")
    tree_size = proof.get("treeSize")
    hashes = proof.get("hashes")
    if not isinstance(log_index, int) or not isinstance(tree_size, int):
        return False, "inclusion_proof_malformed"
    if not isinstance(hashes, list):
        return False, "inclusion_proof_malformed"
    try:
        computed = inclusion_root(leaf_payload, log_index, tree_size, hashes)
    except (TypeError, ValueError):
        return False, "inclusion_proof_malformed"
    if computed is None:
        return False, "inclusion_proof_uncomputable"
    if computed != root_hash:
        return False, "inclusion_root_mismatch"
    return True, "ok"


def checkpoint_digest_for_entry(entry: dict) -> str:
    """The checkpoint digest an entry speaks about, or raise if it speaks about none."""
    return artifact_digest(entry)


def canonical_checkpoint_digest(checkpoint: dict) -> str:
    return canonical_sha256(checkpoint)
