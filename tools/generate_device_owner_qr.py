#!/usr/bin/env python3
"""Generate Android Device Owner provisioning QR SVGs.

The Android Enterprise setup QR carries a JSON payload.  The payload binds the
DPC download to the APK's signing certificate, not merely to its HTTPS URL.
The generator also emits a plain-text ADB command QR for manual provisioning;
that QR is not an Android Setup Wizard payload.

Requires the third-party ``qrcode`` package.  A reproducible invocation is:

    uv run --with 'qrcode>=7.4,<9' tools/generate_device_owner_qr.py ...
"""

from __future__ import annotations

import argparse
import base64
import json
import re
import shutil
import subprocess
import sys
from pathlib import Path
from typing import Any
from urllib.parse import urljoin

try:
    import qrcode
    from qrcode.constants import ERROR_CORRECT_M
    from qrcode.image.svg import SvgPathImage
except ImportError as exc:  # pragma: no cover - exercised by the CLI guard
    raise SystemExit(
        "qrcode is required; run with "
        "uv run --with 'qrcode>=7.4,<9' tools/generate_device_owner_qr.py ..."
    ) from exc

PACKAGE = "com.jeffers.phonediary"
ADMIN_COMPONENT = f"{PACKAGE}/.admin.PhoneDiaryAdmin"
PROVISIONING_VARIANTS = (
    ("system-apps-disabled", False),
    ("system-apps-enabled", True),
)
ADB_SVG_FILENAME = "device-owner-adb-command.svg"
ADB_TEXT_FILENAME = "device-owner-adb-command.txt"

SIGNATURE_DIGEST_RE = re.compile(
    r"certificate SHA-256 digest:\s*([0-9a-fA-F:]+)",
)


def signature_checksum_from_digest(digest: str) -> str:
    """Convert apksigner's hex certificate digest to Android's QR encoding."""

    normalized = digest.replace(":", "").strip()
    if len(normalized) != 64 or re.fullmatch(r"[0-9a-fA-F]{64}", normalized) is None:
        raise ValueError("expected a 32-byte SHA-256 certificate digest")
    return base64.urlsafe_b64encode(bytes.fromhex(normalized)).decode("ascii").rstrip("=")


def read_signature_checksum(apk: Path, apksigner: str | None) -> str:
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
        check=True,
        capture_output=True,
        text=True,
    )
    match = SIGNATURE_DIGEST_RE.search(result.stdout + result.stderr)
    if match is None:
        raise SystemExit(f"no SHA-256 signer digest found for {apk}")
    return signature_checksum_from_digest(match.group(1))


def build_payload(
    download_url: str,
    signature_checksum: str,
    leave_all_system_apps_enabled: bool,
) -> dict[str, Any]:
    """Build an Android Enterprise QR payload for one system-app policy."""

    return {
        "android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME": ADMIN_COMPONENT,
        "android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION": download_url,
        "android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM": signature_checksum,
        "android.app.extra.PROVISIONING_SKIP_ENCRYPTION": False,
        "android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED": leave_all_system_apps_enabled,
    }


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
    image = code.make_image(image_factory=SvgPathImage)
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
        "--output-dir",
        type=Path,
        default=Path("docs/assets/device-owner"),
        help="directory for generated SVG and payload files",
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

    signature_checksum = read_signature_checksum(apk, args.apksigner)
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

    adb_command = (
        "adb shell dpm set-device-owner "
        f"{ADMIN_COMPONENT}\nadb shell dpm list-owners"
    )
    (output_dir / ADB_TEXT_FILENAME).write_text(adb_command + "\n", encoding="utf-8")
    write_qr(output_dir / ADB_SVG_FILENAME, adb_command)

    print(f"APK: {apk}")
    print(f"Download URL: {download_url}")
    print(f"Signer checksum: {signature_checksum}")
    print(f"Wrote: {output_dir / ADB_SVG_FILENAME}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
