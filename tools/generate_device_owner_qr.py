#!/usr/bin/env python3
"""Generate Android Device Owner provisioning QR SVGs.

The Android Enterprise setup QR carries a JSON payload.  The payload binds the
DPC download to the APK's signing certificate, not merely to its HTTPS URL.

A *zero-touch* QR is the same document plus one more key: the admin extras
bundle, which is how a portal hands a factory-reset phone its pairing token
without a keyboard.  Pass ``--portal-url``, ``--supabase-url``, ``--token`` and
``--nickname`` to include it; the keys are the flat ones
``android/feature-admin`` parses, and the same contract file the portal and the
phone's unit tests read is ``contracts/zerotouch-bundle.json``.

Requires the third-party ``qrcode`` package, installed from the hash-pinned lockfile
``tools/requirements-qr.lock`` (R10-SC-01) into a throwaway interpreter.  A
reproducible invocation is what ``tools/build-release.sh`` does:

    uv venv .qr-venv
    uv pip install --require-hashes --no-deps -r tools/requirements-qr.lock
    env -i PATH=/usr/bin:/bin tools/generate_device_owner_qr.py ...

The square binds one signing certificate.  ``apksigner`` reporting more than one signer
is refused rather than silently taking the first: a second signer can rotate the
certificate a phone will accept for this package, and the provisioning document has to
name exactly one.  Set ``PINNED_SIGNER_SHA256`` (or pass ``--pinned-signer-sha256``) and
a digest that is not that one is refused too — the pin is what stops a release built
with the wrong key from producing a square that looks authoritative (R12-SC-06).
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path
from typing import Any
from urllib.parse import urljoin, urlparse

try:
    import qrcode
    from qrcode.constants import ERROR_CORRECT_M
    from qrcode.image.svg import SvgPathImage
except ImportError as exc:  # pragma: no cover - exercised by the CLI guard
    raise SystemExit(
        "qrcode is required; install it from the hash-pinned lockfile:\n"
        "  uv pip install --require-hashes --no-deps -r tools/requirements-qr.lock"
    ) from exc


class WhiteBackgroundSvgPathImage(SvgPathImage):
    """Render a solid white canvas behind the black QR modules."""

    background = "#ffffff"


PACKAGE = "com.jeffers.phonediary"
EXTRAS_KEY = "android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE"
FULLY_MANAGED = "fully_managed"
LOOPBACK_HOSTS = ("127.0.0.1", "localhost", "[::1]")
TOKEN_RE = re.compile(r"^[A-Za-z0-9_-]{43}$")
ADMIN_COMPONENT = f"{PACKAGE}/.admin.PhoneDiaryAdmin"
PROVISIONING_VARIANTS = (
    ("system-apps-disabled", False),
    ("system-apps-enabled", True),
)

SIGNATURE_DIGEST_RE = re.compile(
    r"certificate SHA-256 digest:\s*([0-9a-fA-F:]+)",
)
# One line per signer, and `apksigner` names the signer that produced each one.
SIGNER_LINE_RE = re.compile(r"^Signer #([0-9]+) certificate SHA-256 digest:\s*([0-9a-fA-F:]+)",
                            re.MULTILINE)


def signature_checksum_from_digest(digest: str) -> str:
    """Convert apksigner's hex certificate digest to Android's QR encoding."""

    normalized = digest.replace(":", "").strip()
    if len(normalized) != 64 or re.fullmatch(r"[0-9a-fA-F]{64}", normalized) is None:
        raise ValueError("expected a 32-byte SHA-256 certificate digest")
    return base64.urlsafe_b64encode(bytes.fromhex(normalized)).decode("ascii").rstrip("=")


def signer_digests(apksigner_output: str) -> list[str]:
    """Every distinct signer certificate digest `apksigner verify --print-certs` named."""

    seen: list[str] = []
    for _, digest in SIGNER_LINE_RE.findall(apksigner_output):
        normalized = digest.replace(":", "").strip().lower()
        if normalized and normalized not in seen:
            seen.append(normalized)
    if not seen:
        # Older/narrower outputs only carry the single "certificate SHA-256 digest"
        # line; fall back to it so this cannot fail open on a tool that prints the
        # digest under a slightly different label.
        seen = [m.replace(":", "").strip().lower()
                for m in SIGNATURE_DIGEST_RE.findall(apksigner_output)]
    return seen


def require_single_signer(digests: list[str], apk: Path) -> str:
    """The one certificate the provisioning square may name.

    More than one signer is refused, not truncated to the first: a multi-signer APK can
    carry a certificate that rotates the identity a phone accepts, and the square has a
    single checksum field — taking "the first" would be a choice nobody reviewed.
    """

    if not digests:
        raise SystemExit(f"no SHA-256 signer digest found for {apk}; refusing to build a square")
    if len(digests) > 1:
        raise SystemExit(
            f"{apk} has {len(digests)} signers; the provisioning square names exactly one"
        )
    return digests[0]


def require_pinned_signer(digest: str, pinned: str | None) -> str:
    """Refuse a certificate that is not the pinned release signer (R12-SC-06)."""

    if not pinned:
        return digest
    expected = pinned.replace(":", "").strip().lower()
    if len(expected) != 64 or re.fullmatch(r"[0-9a-f]{64}", expected) is None:
        raise SystemExit("PINNED_SIGNER_SHA256 must be a 32-byte SHA-256 hex digest")
    if digest != expected:
        raise SystemExit(
            f"the APK is signed by {digest[:16]}…, not the pinned signer {expected[:16]}…"
        )
    return digest


def read_signature_checksum(
    apk: Path,
    apksigner: str | None,
    pinned_signer_sha256: str | None = None,
) -> str:
    """Read the release certificate digest through the Android SDK tool."""

    executable = apksigner or shutil.which("apksigner")
    if executable is None:
        sdk_root = Path.home() / "Android" / "Sdk" / "build-tools"
        candidates = sorted(sdk_root.glob("*/apksigner"))
        if candidates:
            executable = str(candidates[-1])
    if executable is None:
        raise SystemExit(
            "apksigner was not found; pass --apksigner or set up the Android SDK"
        )

    result = subprocess.run(
        [executable, "verify", "--print-certs", str(apk)],
        check=False,
        capture_output=True,
        text=True,
    )
    output = result.stdout + result.stderr
    if result.returncode != 0:
        # An APK apksigner cannot verify is one whose signer nobody established; a
        # traceback here would read as a bug in this script rather than a refusal.
        raise SystemExit(f"apksigner could not verify {apk}: {output.strip()[-400:]}")
    digest = require_pinned_signer(require_single_signer(signer_digests(output), apk),
                                   pinned_signer_sha256)
    return signature_checksum_from_digest(digest)


def acceptable_url(value: str) -> bool:
    """HTTPS, or HTTP on this machine — the phone applies the same rule."""

    if not value or len(value) > 200 or any(char.isspace() for char in value):
        return False
    parts = urlparse(value)
    if not parts.hostname:
        return False
    if parts.scheme == "https":
        return True
    return parts.scheme == "http" and parts.hostname in LOOPBACK_HOSTS


def build_extras(
    portal_url: str,
    supabase_url: str,
    token: str,
    nickname: str,
    profile: str = FULLY_MANAGED,
) -> dict[str, str]:
    """The admin extras bundle a zero-touch square carries, as the phone parses it.

    A dict, because the target key's value is a JSON *object*: Android flattens it into the
    PersistableBundle that reaches `DevicePolicyManager.EXTRA_PROVISIONING_ADMIN_EXTRAS_BUNDLE`
    in the DPC's provisioning intent. A string here would arrive as a String extra and no
    Bundle at all, which the app cannot read.
    """

    name = nickname.strip()
    if not TOKEN_RE.fullmatch(token or ""):
        raise SystemExit("the provisioning token must be 43 url-safe characters")
    if not name or len(name) > 60:
        raise SystemExit("the nickname must be 1..60 characters")
    if not acceptable_url(portal_url) or not acceptable_url(supabase_url):
        raise SystemExit("portal and backend URLs must be HTTPS (or loopback HTTP)")
    if profile not in (FULLY_MANAGED, "managed_profile"):
        raise SystemExit("unknown provisioning profile")
    return {
        "portal_url": portal_url,
        "supabase_url": supabase_url,
        "token": token,
        "nickname": name,
        "profile": profile,
    }


def build_payload(
    download_url: str,
    signature_checksum: str,
    leave_all_system_apps_enabled: bool,
    extras: str | None = None,
) -> dict[str, Any]:
    """Build an Android Enterprise QR payload for one system-app policy.

    ``extras`` turns the square into a zero-touch one: the same provisioning document
    plus the bundle that makes the phone pair itself after it is provisioned. The bundle is
    nested under its own key because the platform flattens that object into a Bundle.
    """

    # Both flags default to false in the platform's ProvisioningParams, and a false that
    # means the default is ~60 bytes of symbol per key — a denser square for a phone camera
    # to resolve, and a document that no longer matches the portal's byte for byte.
    payload: dict[str, Any] = {
        "android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME": ADMIN_COMPONENT,
        "android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION": download_url,
        "android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM": signature_checksum,
    }
    if leave_all_system_apps_enabled:
        payload["android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED"] = True
    if extras is not None:
        payload[EXTRAS_KEY] = extras
    return payload


def latest_release_from_index(repo_dir: Path, base_url: str) -> tuple[Path, str]:
    """Resolve the highest Phone Diary version from a local F-Droid v2 index."""

    index_path = repo_dir / "index-v2.json"
    try:
        index = json.loads(index_path.read_text(encoding="utf-8"))
        versions = index["packages"][PACKAGE]["versions"]
        latest = max(
            versions.values(),
            key=lambda item: int(item["manifest"]["versionCode"]),
        )
        filename = str(latest["file"]["name"]).lstrip("/")
    except (KeyError, TypeError, ValueError, json.JSONDecodeError) as exc:
        raise SystemExit(f"could not resolve {PACKAGE} from {index_path}: {exc}") from exc

    apk = repo_dir / filename
    if not apk.is_file():
        raise SystemExit(f"indexed APK is missing: {apk}")
    return apk, urljoin(base_url.rstrip("/") + "/", filename)


def write_qr(path: Path, value: str) -> None:
    """Write a deterministic SVG QR code."""

    code = qrcode.QRCode(
        version=None,
        error_correction=ERROR_CORRECT_M,
        box_size=10,
        border=4,
    )
    code.add_data(value)
    code.make(fit=True)
    image = code.make_image(image_factory=WhiteBackgroundSvgPathImage)
    with path.open("wb") as stream:
        image.save(stream)


def parse_args(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--apk", type=Path, help="APK whose signing certificate is embedded")
    source.add_argument(
        "--repo-dir",
        type=Path,
        help="local F-Droid repo; selects the highest indexed Phone Diary version",
    )
    parser.add_argument(
        "--download-url",
        help="public HTTPS URL for --apk (required with --apk)",
    )
    parser.add_argument(
        "--download-base-url",
        help="public repo URL for --repo-dir, for example https://host/repo",
    )
    parser.add_argument(
        "--apksigner",
        help="optional path to the Android SDK apksigner executable",
    )
    parser.add_argument(
        "--pinned-signer-sha256",
        default=os.environ.get("PINNED_SIGNER_SHA256"),
        help="refuse an APK signed by any other certificate (default: $PINNED_SIGNER_SHA256)",
    )
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=Path("docs/assets/device-owner"),
        help="directory for generated SVG and payload files",
    )
    zero_touch = parser.add_argument_group(
        "zero-touch",
        "include the admin extras bundle that makes a scanned phone pair itself; "
        "all four of portal-url, supabase-url, token and nickname are required together",
    )
    zero_touch.add_argument("--portal-url", help="public portal origin, e.g. https://portal.example")
    zero_touch.add_argument("--supabase-url", help="backend URL the phone should use")
    zero_touch.add_argument("--token", help="43-character provisioning token from the portal")
    zero_touch.add_argument("--nickname", help="what the phone is called in the family")
    zero_touch.add_argument(
        "--profile",
        default=FULLY_MANAGED,
        choices=(FULLY_MANAGED, "managed_profile"),
        help="provisioning profile (default: fully_managed)",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv or sys.argv[1:])

    if args.apk is not None:
        if not args.download_url:
            raise SystemExit("--download-url is required with --apk")
        apk = args.apk
        download_url = args.download_url
    else:
        if not args.download_base_url:
            raise SystemExit("--download-base-url is required with --repo-dir")
        apk, download_url = latest_release_from_index(args.repo_dir, args.download_base_url)

    if not apk.is_file():
        raise SystemExit(f"APK does not exist: {apk}")
    if not download_url.startswith("https://"):
        raise SystemExit("the provisioning download URL must use HTTPS")

    extras = None
    if any(value is not None for value in (args.portal_url, args.supabase_url, args.token, args.nickname)):
        missing = [
            flag
            for flag, value in (
                ("--portal-url", args.portal_url),
                ("--supabase-url", args.supabase_url),
                ("--token", args.token),
                ("--nickname", args.nickname),
            )
            if value is None
        ]
        if missing:
            raise SystemExit(f"zero-touch needs {', '.join(missing)} as well")
        extras = build_extras(
            args.portal_url,
            args.supabase_url,
            args.token,
            args.nickname,
            args.profile,
        )

    signature_checksum = read_signature_checksum(
        apk, args.apksigner, args.pinned_signer_sha256
    )
    output_dir = args.output_dir
    output_dir.mkdir(parents=True, exist_ok=True)

    obsolete_outputs = (
        output_dir / "device-owner-provisioning.json",
        output_dir / "device-owner-provisioning.svg",
    )
    for obsolete in obsolete_outputs:
        obsolete.unlink(missing_ok=True)

    for suffix, leave_all_system_apps_enabled in PROVISIONING_VARIANTS:
        payload = build_payload(
            download_url,
            signature_checksum,
            leave_all_system_apps_enabled,
            extras,
        )
        payload_path = output_dir / f"device-owner-provisioning-{suffix}.json"
        svg_path = output_dir / f"device-owner-provisioning-{suffix}.svg"
        payload_path.write_text(
            json.dumps(payload, indent=2, sort_keys=True) + "\n",
            encoding="utf-8",
        )
        write_qr(
            svg_path,
            json.dumps(payload, separators=(",", ":"), ensure_ascii=True),
        )
        print(f"Wrote: {payload_path}")
        print(f"Wrote: {svg_path}")

    print(f"APK: {apk}")
    print(f"Download URL: {download_url}")
    print(f"Signer checksum: {signature_checksum}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
