#!/usr/bin/env python3
"""Focused tests for the Device Owner QR generator."""

from __future__ import annotations

import base64
import importlib.util
import json
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location(
    "generate_device_owner_qr",
    ROOT / "tools" / "generate_device_owner_qr.py",
)
if SPEC is None or SPEC.loader is None:
    raise RuntimeError("could not load QR generator")
MODULE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MODULE)


class DeviceOwnerQrTest(unittest.TestCase):
    def test_signature_checksum_is_urlsafe_base64_without_padding(self) -> None:
        digest = "4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723"
        expected = base64.urlsafe_b64encode(bytes.fromhex(digest)).decode().rstrip("=")
        self.assertEqual(MODULE.signature_checksum_from_digest(digest), expected)
        self.assertNotIn("=", expected)

    def test_payload_binds_component_url_and_signer(self) -> None:
        payload_disabled = MODULE.build_payload(
            "https://fdroid.example/repo/phone-diary.apk",
            "certificate-checksum",
            False,
        )
        payload_enabled = MODULE.build_payload(
            "https://fdroid.example/repo/phone-diary.apk",
            "certificate-checksum",
            True,
        )
        self.assertEqual(
            payload_disabled["android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME"],
            "com.jeffers.phonediary/.admin.PhoneDiaryAdmin",
        )
        self.assertEqual(
            payload_disabled["android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION"],
            "https://fdroid.example/repo/phone-diary.apk",
        )
        self.assertEqual(
            payload_disabled["android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM"],
            "certificate-checksum",
        )
        self.assertFalse(payload_disabled["android.app.extra.PROVISIONING_SKIP_ENCRYPTION"])
        self.assertFalse(payload_disabled["android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED"])
        self.assertTrue(payload_enabled["android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED"])

    def test_svg_and_payload_are_written(self) -> None:
        payload = MODULE.build_payload(
            "https://fdroid.example/repo/a.apk",
            "checksum",
            False,
        )
        with tempfile.TemporaryDirectory() as directory:
            output_dir = Path(directory)
            MODULE.write_qr(output_dir / "payload.svg", json.dumps(payload))
            svg = (output_dir / "payload.svg").read_text(encoding="utf-8")
            self.assertTrue(svg.startswith("<?xml"))
            self.assertIn("<svg", svg)
            self.assertIn('<rect fill="#ffffff"', svg)
            self.assertLess(svg.index("<rect"), svg.index("<path"))


if __name__ == "__main__":
    unittest.main()
