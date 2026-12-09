#!/usr/bin/env python3
"""Regenerate portal/test/qr-reference.json from an independent encoder.

`portal/src/lib/qr-svg.js` is checked against symbols produced by python-qrcode, which
shares no code with it. Each case records the version and mask the other library chose;
the JavaScript test then asks for that version and mask explicitly, so the comparison is
about geometry — encoding, error correction, interleaving, placement, format bits, version
bits — and not about which mask won a penalty contest.

Run it with the pinned encoder, from the repository root:

    uv run --with 'qrcode>=7.4,<9' tools/gen-qr-reference.py

The cases below are the corpus: versions 1-4 for a pairing link, versions 7, 10 and 12 for
the zero-touch bundle on its own, and versions 20 and 22 for the *document* the portal
actually encodes — Android's own `android.app.extra.PROVISIONING_*` keys spelled out around
that bundle, which is 640-720 bytes and therefore a symbol far past version 13. A reference
that only covered the small symbol would pin the half of the encoder that never changes and
leave the half a real square needs unchecked.
"""

from __future__ import annotations

import json
from pathlib import Path

import qrcode
from qrcode.constants import ERROR_CORRECT_M

REFERENCE = Path("portal/test/qr-reference.json")

# The payload the portal writes into a provisioning QR, compacted the way it is written.
PROVISIONING_BUNDLE = json.dumps(
    {
        "portal_url": "https://portal.freyajeffers.rocks",
        "supabase_url": "https://uwkvafirzncltapkbnjx.supabase.co",
        "token": "Gx7vQ2mB9rT4sK1pL8nC3dF6hJ0wY5zA2bE4uM7iP9q",
        "nickname": "Casey's phone",
        "profile": "fully_managed",
    },
    separators=(",", ":"),
    ensure_ascii=True,
)

# A nickname at the server's sixty-character limit, which pushes the same bundle to a
# version whose data blocks are split across two groups.
LONG_NICKNAME_BUNDLE = PROVISIONING_BUNDLE.replace("Casey's phone", "C" * 60)

# The document the portal encodes: the platform's own extras keys, in the order
# `zeroTouchPayload` writes them, with the bundle nested under its own key. This is the
# payload that made version 13 too small — the bundle above is only its innermost object.
ZERO_TOUCH_DOCUMENT = json.dumps(
    {
        "android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME":
            "com.jeffers.phonediary/.admin.PhoneDiaryAdmin",
        "android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION":
            "https://fdroid.freyajeffers.rocks/repo/com.jeffers.phonediary_2026120802.apk",
        "android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM":
            "T3vcIJLEhW_sRl-Xw2r-cD--okc9YyjgiH5QpAuNdyM",
        "android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE": json.loads(PROVISIONING_BUNDLE),
    },
    separators=(",", ":"),
    ensure_ascii=True,
)

# The same document at its worst: a sixty-character nickname and two long host names, which
# is what a family on a project with a long reference sees.
ZERO_TOUCH_DOCUMENT_LONG = (
    ZERO_TOUCH_DOCUMENT
    .replace("Casey's phone", "C" * 60)
    .replace("https://portal.freyajeffers.rocks", "https://portal.example-long-domain-name.test")
    .replace(
        "https://uwkvafirzncltapkbnjx.supabase.co",
        "https://averylongprojectreferenceidentifier.supabase.co",
    )
)

CASES = [
    ("version 1, alphanumeric mode: the smallest symbol this encoder can emit", "A"),
    ("version 1, alphanumeric mode with the shift table's space and letters", "HELLO WORLD"),
    ("the pairing link the portal renders, in byte mode", "phonediary://pair?code=ABCDEFGH"),
    ("version 4, byte mode, exactly the old 62-byte ceiling", "x" * 62),
    ("version 7: the first symbol with an 18-bit version field", "y" * 120),
    ("version 10: the first symbol with a 16-bit character count", PROVISIONING_BUNDLE),
    ("version 12: two data groups and a long nickname", LONG_NICKNAME_BUNDLE),
    ("version 20: the whole provisioning document a real square carries", ZERO_TOUCH_DOCUMENT),
    ("version 22: that document with a sixty-character nickname", ZERO_TOUCH_DOCUMENT_LONG),
]

NOTE = (
    "Reference symbols from python-qrcode (QRCode(error_correction=ERROR_CORRECT_M, "
    "box_size=1, border=0, mask_pattern=…), make(fit=False)), an implementation that shares "
    "no code with portal/src/lib/qr-svg.js. Each entry records the version and the mask that "
    "library chose; the test asks for that version and mask explicitly, so the comparison is "
    "about geometry — encoding, error correction, interleaving, placement, format bits and "
    "the 18-bit version field — and not about which mask won a penalty contest. Regenerate "
    "with tools/gen-qr-reference.py."
)


def matrix(text: str, version: int, mask: int) -> list[str]:
    code = qrcode.QRCode(
        version=version,
        error_correction=ERROR_CORRECT_M,
        box_size=1,
        border=0,
        mask_pattern=mask,
    )
    # `optimize=0` keeps the whole payload in one mode. python-qrcode will otherwise split a
    # text into alphanumeric and byte segments and save a few dozen bits, which is a fine
    # idea and not what portal/src/lib/qr-svg.js does: comparing a multi-segment symbol with
    # a single-segment one is comparing two different encodings of the same string.
    code.add_data(text, optimize=0)
    code.make(fit=False)
    return ["".join("#" if module else "." for module in row) for row in code.get_matrix()]


def best_mask(text: str, version: int) -> int:
    """The mask the library picks for this payload — its penalty contest, not ours."""
    code = qrcode.QRCode(
        version=version,
        error_correction=ERROR_CORRECT_M,
        box_size=1,
        border=0,
    )
    code.add_data(text, optimize=0)
    return code.best_mask_pattern()


def main() -> int:
    cases = []
    for why, text in CASES:
        version = 0
        for candidate in range(1, 31):
            try:
                matrix(text, candidate, 0)
            except Exception:  # noqa: BLE001 - the library raises on "does not fit"
                continue
            version = candidate
            break
        if not version:
            raise SystemExit(f"payload does not fit: {text[:40]}…")
        mask = best_mask(text, version)
        rows = matrix(text, version, mask)
        cases.append(
            {
                "why": why,
                "text": text,
                "version": version,
                "mask": mask,
                "rows": rows,
            }
        )
        print(f"v{version} m{mask} {len(text)} bytes -> {len(rows)}x{len(rows[0])}")

    REFERENCE.write_text(
        json.dumps({"note": NOTE, "cases": cases}, indent=1, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )
    print(f"Wrote: {REFERENCE} ({len(cases)} cases)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
