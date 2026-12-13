#!/usr/bin/env python3
"""RFC 8785 (JCS) canonical JSON, the one serialisation every digest in this tree uses.

Why a canonical form at all
---------------------------

A hash is only evidence if the thing hashed has exactly one spelling. `json.dumps` has
several (key order, separators, `ensure_ascii`, float formatting), so two implementations
of "the same" object can disagree while both being right, and the disagreement surfaces
years later as a chain that no longer verifies. The repository already made this choice
for policy envelopes (`PolicyEnvelopeV2.kt`, `sign-policy/envelope.mjs`), for the Rekor
SET (`JcsCanonical.kt`) and for the sneakernet container; this module is the Python half
of the same rule so the witnessing monitor and the offline verifiers hash what the phone
and the browser hash.

The two rules that actually bite
--------------------------------

* **Key order is UTF-16 code units, not code points.** Python sorts strings by code point,
  so `"\\uffff"` sorts after `"😀"` here and before it in JavaScript. Sorting the UTF-16-BE
  encoding reproduces what every other surface does, and a bundle built by one and checked
  by the other stops disagreeing over an emoji in a device nickname.
* **Numbers are ECMAScript `Number::toString`.** Integers are exact and formatted plainly;
  floats go through the shortest round-trip representation with JavaScript's exponent
  spelling (`1e-7`, not Python's `1e-07`), and `-0.0` is `0`. Integers outside the safe
  range are refused rather than silently rounded, because a `local_seq` that lost its last
  digit would verify against the wrong row.

Anything this module refuses, it refuses loudly (`JCSError` / `Unsupported`), because the
alternative to a refusal here is a digest over a guess.

Run the parity check against the JavaScript half with:

    python3 tools/verify/test_verify_bundle.py
    node --test tools/verify/test_verify_html.mjs
"""

from __future__ import annotations

import hashlib
import math


class JCSError(Exception):
    """A value that RFC 8785 cannot represent, or cannot represent unambiguously."""


class Unsupported(JCSError):
    """A type with no JCS spelling at all (bytes, sets, objects)."""


MAX_SAFE_INTEGER = 2**53 - 1

_SHORT_ESCAPES = {
    '"': '\\"',
    "\\": "\\\\",
    "\b": "\\b",
    "\f": "\\f",
    "\n": "\\n",
    "\r": "\\r",
    "\t": "\\t",
}


def _escape_string(value: str) -> str:
    out = ['"']
    for char in value:
        escape = _SHORT_ESCAPES.get(char)
        if escape is not None:
            out.append(escape)
            continue
        code = ord(char)
        if code < 0x20:
            out.append("\\u%04x" % code)
            continue
        # Lone surrogates cannot be encoded as UTF-8; a payload that carries one is a
        # decoding bug upstream and hashing it here would produce bytes nobody can re-read.
        if 0xD800 <= code <= 0xDFFF:
            raise JCSError("lone surrogate in string")
        out.append(char)
    out.append('"')
    return "".join(out)


def _expand_exponent(mantissa: str, exponent: int) -> str:
    """Write `mantissa × 10^exponent` in plain decimal, the way JavaScript would."""
    sign = ""
    if mantissa.startswith("-"):
        sign, mantissa = "-", mantissa[1:]
    whole, _, fraction = mantissa.partition(".")
    digits = whole + fraction
    point = len(whole) + exponent
    if point <= 0:
        return sign + "0." + "0" * (-point) + digits
    if point >= len(digits):
        return sign + digits + "0" * (point - len(digits))
    return sign + digits[:point] + "." + digits[point:]


def _format_number(value: float) -> str:
    if not math.isfinite(value):
        raise JCSError("NaN and infinities have no JSON spelling")
    if value == 0:
        # Covers -0.0, which ECMAScript prints as "0".
        return "0"
    if value == int(value) and abs(value) <= MAX_SAFE_INTEGER:
        return str(int(value))
    text = repr(float(value))
    mantissa, has_exponent, exponent_text = text.partition("e")
    if not has_exponent:
        return text
    exponent = int(exponent_text)
    # ECMAScript prints 1e-6 .. 1e21 in full decimal and uses exponent form outside it;
    # Python switches at 1e-4, so the two disagree over values a latitude can plausibly
    # take and the disagreement would only show up as a digest that fails to match.
    if 1e-6 <= abs(value) < 1e21:
        return _expand_exponent(mantissa, exponent)
    mantissa = mantissa.rstrip("0").rstrip(".") if "." in mantissa else mantissa
    # JavaScript writes "1e+21" and "1e-7": a sign always, no zero padding.
    return f"{mantissa}e{'+' if exponent >= 0 else '-'}{abs(exponent)}"


def _sort_key(key: str) -> bytes:
    return key.encode("utf-16-be")


def _write(value, out: list[str], depth: int) -> None:
    if depth > 64:
        raise JCSError("nesting deeper than 64 levels")
    if value is None:
        out.append("null")
        return
    if value is True:
        out.append("true")
        return
    if value is False:
        out.append("false")
        return
    if isinstance(value, str):
        out.append(_escape_string(value))
        return
    if isinstance(value, int):
        if abs(value) > MAX_SAFE_INTEGER:
            raise JCSError("integer outside the IEEE-754 safe range")
        out.append(str(value))
        return
    if isinstance(value, float):
        out.append(_format_number(value))
        return
    if isinstance(value, (list, tuple)):
        out.append("[")
        for index, item in enumerate(value):
            if index:
                out.append(",")
            _write(item, out, depth + 1)
        out.append("]")
        return
    if isinstance(value, dict):
        for key in value:
            if not isinstance(key, str):
                raise Unsupported(f"object key is {type(key).__name__}, not str")
        out.append("{")
        for index, key in enumerate(sorted(value, key=_sort_key)):
            if index:
                out.append(",")
            out.append(_escape_string(key))
            out.append(":")
            _write(value[key], out, depth + 1)
        out.append("}")
        return
    raise Unsupported(f"{type(value).__name__} has no canonical JSON spelling")


def jcs(value) -> str:
    """The canonical UTF-8 text of `value`, per RFC 8785."""
    out: list[str] = []
    _write(value, out, 0)
    return "".join(out)


def jcs_bytes(value) -> bytes:
    return jcs(value).encode("utf-8")


def sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def canonical_sha256(value) -> str:
    """`sha256` of the JCS bytes — the digest form used for every chained object here."""
    return sha256_hex(jcs_bytes(value))


def zero_hash() -> str:
    """The genesis link: a chain's first object points at sixty-four zeroes."""
    return "0" * 64


def is_sha256_hex(value: object) -> bool:
    if not isinstance(value, str) or len(value) != 64:
        return False
    return all(char in "0123456789abcdef" for char in value)
