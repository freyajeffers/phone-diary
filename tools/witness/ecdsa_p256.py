#!/usr/bin/env python3
"""ECDSA over NIST P-256 (secp256r1) verification, in the standard library.

Why hand-rolled
---------------

The online half of this system verifies Sigstore's Signed Entry Timestamps in Node, where
`crypto` does it. The offline half has to do the same thing on a parent's machine with
nothing installed — a verifier that needs `pip install cryptography` is a verifier that
does not run on the laptop someone actually has, and one that shells out to `openssl` is
one that silently depends on the system's provider configuration. So: the curve
arithmetic, the DER parsing and the verification equation live here, with no imports
beyond `hashlib`.

What this is not
----------------

This is **verification only**. There is no signing, no nonce generation and no secret
material, so the operations are written for readability rather than constant time; there
is nothing here for a timing side channel to leak. Both halves of a signature are
accepted (`s` and `n - s` verify; ECDSA malleability does not matter when what is being
checked is "the log signed this", not a consensus value).

The rules it enforces are the ones that make a refusal meaningful: the point must be on
the curve, `r` and `s` must be in `[1, n-1]`, and a signature that parses but does not
verify returns `False` rather than raising — a caller that cannot tell "malformed" from
"wrong" cannot report which of the two it is.
"""

from __future__ import annotations

import base64
import hashlib

# NIST P-256 domain parameters (FIPS 186-4 D.1.2.3).
P = 0xFFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF
A = P - 3
B = 0x5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B
N = 0xFFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551
GX = 0x6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296
GY = 0x4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5

OID_EC_PUBLIC_KEY = bytes.fromhex("2a8648ce3d0201")  # 1.2.840.10045.2.1
OID_PRIME256V1 = bytes.fromhex("2a8648ce3d030107")  # 1.2.840.10045.3.1.7


class KeyError_(Exception):
    """A key or signature that cannot be read as P-256 material."""


def _read_tlv(data: bytes, offset: int) -> tuple[int, bytes, int]:
    """Read one DER TLV at `offset`; return (tag, value, next offset)."""
    if offset + 2 > len(data):
        raise KeyError_("truncated DER")
    tag = data[offset]
    length = data[offset + 1]
    cursor = offset + 2
    if length & 0x80:
        count = length & 0x7F
        if count == 0 or count > 3 or cursor + count > len(data):
            raise KeyError_("unsupported DER length")
        length = int.from_bytes(data[cursor : cursor + count], "big")
        cursor += count
    end = cursor + length
    if end > len(data):
        raise KeyError_("truncated DER value")
    return tag, data[cursor:end], end


def _is_point_on_curve(x: int, y: int) -> bool:
    if not (0 <= x < P and 0 <= y < P):
        return False
    return (y * y - (x * x * x + A * x + B)) % P == 0


def _decode_point(raw: bytes) -> tuple[int, int]:
    if len(raw) == 65 and raw[0] == 0x04:
        x = int.from_bytes(raw[1:33], "big")
        y = int.from_bytes(raw[33:], "big")
    elif len(raw) == 33 and raw[0] in (0x02, 0x03):
        x = int.from_bytes(raw[1:], "big")
        # Recover y from the curve equation: y^2 = x^3 + ax + b.
        y_squared = (pow(x, 3, P) + A * x + B) % P
        y = pow(y_squared, (P + 1) // 4, P)
        if (y * y - y_squared) % P != 0:
            raise KeyError_("compressed point is not on the curve")
        if (y & 1) != (raw[0] & 1):
            y = P - y
    else:
        raise KeyError_("unsupported EC point encoding")
    if not _is_point_on_curve(x, y):
        raise KeyError_("EC point is not on P-256")
    return x, y


def parse_public_key(pem_or_der: str | bytes) -> tuple[int, int]:
    """Parse a SubjectPublicKeyInfo (PEM or DER) into a P-256 affine point."""
    if isinstance(pem_or_der, str):
        text = pem_or_der.strip()
        if text.startswith("-----BEGIN"):
            body = "".join(
                line
                for line in text.splitlines()
                if line and not line.startswith("-----")
            )
            der = base64.b64decode(body)
        else:
            der = base64.b64decode(text)
    else:
        der = pem_or_der

    tag, sequence, _ = _read_tlv(der, 0)
    if tag != 0x30:
        raise KeyError_("SPKI is not a SEQUENCE")
    tag, algorithm, cursor = _read_tlv(sequence, 0)
    if tag != 0x30:
        raise KeyError_("AlgorithmIdentifier is not a SEQUENCE")
    tag, oid, inner = _read_tlv(algorithm, 0)
    if tag != 0x06 or oid != OID_EC_PUBLIC_KEY:
        raise KeyError_("not an EC public key")
    tag, curve_oid, _ = _read_tlv(algorithm, inner)
    if tag != 0x06 or curve_oid != OID_PRIME256V1:
        raise KeyError_("not the P-256 curve")
    tag, bit_string, _ = _read_tlv(sequence, cursor)
    if tag != 0x03 or not bit_string or bit_string[0] != 0x00:
        raise KeyError_("public key is not a whole-octet BIT STRING")
    return _decode_point(bit_string[1:])


def parse_signature(der_signature: bytes) -> tuple[int, int]:
    """Parse an ECDSA-Sig-Value `SEQUENCE { r INTEGER, s INTEGER }`."""
    tag, sequence, _ = _read_tlv(der_signature, 0)
    if tag != 0x30:
        raise KeyError_("signature is not a SEQUENCE")
    tag, r_bytes, cursor = _read_tlv(sequence, 0)
    if tag != 0x02:
        raise KeyError_("r is not an INTEGER")
    tag, s_bytes, _ = _read_tlv(sequence, cursor)
    if tag != 0x02:
        raise KeyError_("s is not an INTEGER")
    r = int.from_bytes(r_bytes, "big")
    s = int.from_bytes(s_bytes, "big")
    if not (1 <= r < N and 1 <= s < N):
        raise KeyError_("signature scalars outside [1, n-1]")
    return r, s


def _point_add(left, right):
    if left is None:
        return right
    if right is None:
        return left
    x1, y1 = left
    x2, y2 = right
    if x1 == x2 and (y1 + y2) % P == 0:
        return None
    if left == right:
        slope = (3 * x1 * x1 + A) * pow(2 * y1, -1, P) % P
    else:
        slope = (y2 - y1) * pow(x2 - x1, -1, P) % P
    x3 = (slope * slope - x1 - x2) % P
    return x3, (slope * (x1 - x3) - y1) % P


def _point_mul(scalar: int, point):
    result = None
    addend = point
    while scalar:
        if scalar & 1:
            result = _point_add(result, addend)
        addend = _point_add(addend, addend)
        scalar >>= 1
    return result


def verify(public_key: tuple[int, int], message: bytes, der_signature: bytes) -> bool:
    """True when `der_signature` is a valid ECDSA-SHA256 signature of `message`."""
    try:
        r, s = parse_signature(der_signature)
    except KeyError_:
        return False
    digest = int.from_bytes(hashlib.sha256(message).digest(), "big")
    # P-256's order is 256 bits, so the digest is used whole (FIPS 186-4 §6.4 step 1).
    w = pow(s, -1, N)
    u1 = digest * w % N
    u2 = r * w % N
    point = _point_add(_point_mul(u1, (GX, GY)), _point_mul(u2, public_key))
    if point is None:
        return False
    return point[0] % N == r


def verify_signature_b64(public_key_pem: str, message: bytes, signature_b64: str) -> bool:
    """Convenience wrapper for the base64 signatures Sigstore publishes."""
    try:
        key = parse_public_key(public_key_pem)
        signature = base64.b64decode(signature_b64, validate=True)
    except (KeyError_, ValueError):
        return False
    return verify(key, message, signature)
