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
        # Both flags default to false on the platform, so an explicit false is bytes a phone
        # camera has to resolve for no meaning: they are written only when they are true.
        self.assertNotIn("android.app.extra.PROVISIONING_SKIP_ENCRYPTION", payload_disabled)
        self.assertNotIn(
            "android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED",
            payload_disabled,
        )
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

    def test_a_plain_square_carries_no_extras(self) -> None:
        payload = MODULE.build_payload("https://fdroid.example/repo/a.apk", "checksum", False)
        self.assertNotIn(MODULE.EXTRAS_KEY, payload)

    def test_a_zero_touch_square_carries_the_flat_bundle(self) -> None:
        token = "Gx7vQ2mB9rT4sK1pL8nC3dF6hJ0wY5zA2bE4uM7iP9q"
        extras = MODULE.build_extras(
            "https://portal.example",
            "https://backend.example",
            token,
            "  Casey's phone  ",
        )
        payload = MODULE.build_payload("https://fdroid.example/repo/a.apk", "checksum", False, extras)
        # A nested object on the wire: Android flattens it into the PersistableBundle that
        # arrives at the DPC's provisioning intent as a Bundle.
        bundle = payload[MODULE.EXTRAS_KEY]
        self.assertIsInstance(bundle, dict)
        self.assertEqual(
            bundle,
            {
                "portal_url": "https://portal.example",
                "supabase_url": "https://backend.example",
                "token": token,
                "nickname": "Casey's phone",
                "profile": "fully_managed",
            },
        )
        # The provisioning document itself is unchanged: zero-touch adds a key, it does not
        # replace the binding to the signed APK.
        self.assertEqual(
            payload["android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME"],
            "com.jeffers.phonediary/.admin.PhoneDiaryAdmin",
        )

    def test_a_zero_touch_square_refuses_what_the_phone_would_refuse(self) -> None:
        token = "Gx7vQ2mB9rT4sK1pL8nC3dF6hJ0wY5zA2bE4uM7iP9q"
        good = ("https://portal.example", "https://backend.example", token, "Casey")
        with self.assertRaises(SystemExit):
            MODULE.build_extras(good[0], good[1], token[:-1], "Casey")
        with self.assertRaises(SystemExit):
            MODULE.build_extras(good[0], good[1], token + "=", "Casey")
        with self.assertRaises(SystemExit):
            MODULE.build_extras(good[0], good[1], token, "   ")
        with self.assertRaises(SystemExit):
            MODULE.build_extras(good[0], good[1], token, "C" * 61)
        # A token over cleartext, to a host that is not this machine.
        with self.assertRaises(SystemExit):
            MODULE.build_extras("http://portal.example", good[1], token, "Casey")
        with self.assertRaises(SystemExit):
            MODULE.build_extras(good[0], good[1], token, "Casey", "carrot")
        # Loopback is the bench exception, on both URLs the phone checks.
        self.assertEqual(
            MODULE.build_extras("http://127.0.0.1:8091", "http://127.0.0.1:54321", token, "Casey")["portal_url"],
            "http://127.0.0.1:8091",
        )


class SignerSelectionTest(unittest.TestCase):
    """One certificate, and the one the release was built with (R12-SC-06).

    The square has a single checksum field, so "which signer" is a decision. Taking the
    first line `apksigner` prints makes that decision accidentally; these tests pin the
    three ways it can be wrong.
    """

    FIRST = "aa" * 32
    SECOND = "bb" * 32

    @staticmethod
    def report(*digests: str, v3: bool = True) -> str:
        lines = ["Verifies", f"Verified using v3 scheme (APK Signature Scheme v3): {'true' if v3 else 'false'}"]
        lines += [
            f"Signer #{index + 1} certificate SHA-256 digest: {digest}"
            for index, digest in enumerate(digests)
        ]
        return "\n".join(lines) + "\n"

    def test_one_signer_is_selected(self) -> None:
        self.assertEqual([self.FIRST], MODULE.signer_digests(self.report(self.FIRST)))

    def test_two_signers_are_both_seen(self) -> None:
        self.assertEqual(
            [self.FIRST, self.SECOND], MODULE.signer_digests(self.report(self.FIRST, self.SECOND))
        )

    def test_a_second_signer_is_refused_rather_than_truncated(self) -> None:
        with self.assertRaises(SystemExit):
            MODULE.require_single_signer([self.FIRST, self.SECOND], Path("a.apk"))

    def test_no_signer_is_refused(self) -> None:
        with self.assertRaises(SystemExit):
            MODULE.require_single_signer([], Path("a.apk"))

    def test_a_signer_that_is_not_the_pin_is_refused(self) -> None:
        with self.assertRaises(SystemExit):
            MODULE.require_pinned_signer(self.FIRST, self.SECOND)

    def test_the_pinned_signer_is_accepted_in_any_case_and_separator(self) -> None:
        coloured = ":".join([self.FIRST[index : index + 2] for index in range(0, 64, 2)]).upper()
        self.assertEqual(self.FIRST, MODULE.require_pinned_signer(self.FIRST, coloured))

    def test_a_malformed_pin_is_refused(self) -> None:
        with self.assertRaises(SystemExit):
            MODULE.require_pinned_signer(self.FIRST, "not-a-digest")

    def test_an_unset_pin_accepts_the_sole_signer(self) -> None:
        self.assertEqual(self.FIRST, MODULE.require_pinned_signer(self.FIRST, None))


if __name__ == "__main__":
    unittest.main()
