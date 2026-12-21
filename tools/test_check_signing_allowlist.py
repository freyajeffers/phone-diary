#!/usr/bin/env python3
"""Negative controls for `tools/check-signing-allowlist.py` (R10-SC-02).

The checker holds a dozen copies of one digest together. A checker that passes
everything is worse than none: it reads as an assurance that the copies agree. Each rule
is broken in turn here, against the real files (and a stubbed `apksigner` for the APK
half), and the test asserts the rule notices.
"""

from __future__ import annotations

import importlib.util
import os
import stat
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location(
    "check_signing_allowlist", ROOT / "tools" / "check-signing-allowlist.py"
)
if SPEC is None or SPEC.loader is None:
    raise RuntimeError("could not load check-signing-allowlist")
GATE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(GATE)

KOTLIN = ROOT / "android/app/src/main/java/com/jeffers/phonediary/update/SigningAllowlist.kt"
PORTAL = ROOT / "portal/src/lib/updates.js"
OWN = GATE.OWN_PACKAGE


class AllowlistTest(unittest.TestCase):
    def setUp(self) -> None:
        self.allowed, self.problems = GATE.load()
        self.assertEqual([], self.problems)
        self.assertIn(OWN, self.allowed)

    def test_the_real_files_agree(self) -> None:
        self.assertEqual([], GATE.kotlin_map_problems(KOTLIN.read_text(), self.allowed))
        self.assertEqual([], GATE.portal_pin_problems(PORTAL.read_text(), self.allowed))

    def test_the_android_pin_disagreeing_is_noticed(self) -> None:
        text = KOTLIN.read_text().replace(self.allowed[OWN], "0" * 64, 1)
        self.assertTrue(any("SigningAllowlist.kt" in p for p in GATE.kotlin_map_problems(text, self.allowed)))

    def test_a_missing_android_package_is_noticed(self) -> None:
        text = KOTLIN.read_text()
        start = text.index('"com.jeffers.pantrycraft" to')
        end = text.index("\n", text.index("3dc2", start))
        self.assertTrue(
            any(
                "pantrycraft" in p
                for p in GATE.kotlin_map_problems(text[:start] + text[end:], self.allowed)
            )
        )

    def test_the_portal_pin_disagreeing_is_noticed(self) -> None:
        text = PORTAL.read_text().replace(self.allowed[OWN], "0" * 64, 1)
        self.assertTrue(GATE.portal_pin_problems(text, self.allowed))

    def test_a_malformed_allowlist_is_noticed(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "allowlist.json"
            path.write_text('{"schema": "pd-signing-allowlist-v1", "packages": {"x.y": "short"}}')
            _, problems = GATE.load(path)
            self.assertTrue(any("64-hex" in p for p in problems))
            self.assertTrue(any("own package" in p for p in problems))

    def test_a_pin_file_entry_disagreeing_is_noticed(self) -> None:
        good = f"Environment=FDROID_PINNED_SIGNERS={OWN}={self.allowed[OWN]}\n"
        self.assertEqual([], GATE.pin_file_problems(good, self.allowed))
        self.assertTrue(GATE.pin_file_problems(good.replace("4f7b", "0f7b"), self.allowed))
        self.assertTrue(GATE.pin_file_problems("", self.allowed))

    def test_the_apk_half_reads_the_staged_bytes(self) -> None:
        """A stub apksigner: the staged APK's signer is whoever the stub says it is."""

        with tempfile.TemporaryDirectory() as directory:
            stub = Path(directory) / "apksigner"
            stub.write_text(
                "#!/bin/sh\n"
                'printf "Verifies\\nNumber of signers: 1\\n"\n'
                'printf "V3.0 Signer: certificate SHA-256 digest: %s\\n" "$STUB_SIGNER"\n'
                'printf "Verified using v3 scheme (APK Signature Scheme v3): %s\\n" "$STUB_V3"\n'
            )
            stub.chmod(stub.stat().st_mode | stat.S_IEXEC)
            staged = Path(directory) / "staged"
            staged.mkdir()
            (staged / f"{OWN}_2026121600.apk").write_bytes(b"apk")
            os.environ["PD_APKSIGNER"] = str(stub)
            os.environ["STUB_SIGNER"] = self.allowed[OWN]
            os.environ["STUB_V3"] = "true"
            try:
                self.assertEqual([], GATE.staged_problems(staged, self.allowed))
                os.environ["STUB_SIGNER"] = "1" * 64
                self.assertTrue(GATE.staged_problems(staged, self.allowed))
                os.environ["STUB_SIGNER"] = self.allowed[OWN]
                os.environ["STUB_V3"] = "false"
                self.assertTrue(GATE.staged_problems(staged, self.allowed))
            finally:
                for name in ("PD_APKSIGNER", "STUB_SIGNER", "STUB_V3"):
                    os.environ.pop(name, None)

    def test_a_real_apk_is_read_by_apksigner(self) -> None:
        """Against the published release, when an SDK with apksigner is present."""

        sdk = Path.home() / "Android" / "Sdk" / "build-tools"
        repo = Path.home() / "Projects" / "fdroid-repo-public" / "repo"
        candidates = sorted(sdk.glob("*/apksigner")) if sdk.is_dir() else []
        apks = sorted(repo.glob(f"{OWN}_*.apk")) if repo.is_dir() else []
        if not candidates or not apks:
            self.skipTest("needs an Android SDK and a published APK")
        signer, count, problems = GATE.apk_signer(apks[-1], str(candidates[-1]))
        self.assertEqual(1, count)
        self.assertEqual(self.allowed[OWN], signer)
        # The newest published APK is v3-signed; older ones predate the scheme gate.
        if not any("not v3" in p for p in problems):
            self.assertEqual([], problems)

    def test_the_command_line_exit_status_follows_the_allowlist(self) -> None:
        """End to end through main(): the file is what the other copies are held to."""

        self.assertEqual(0, GATE.main(["check"]))
        with tempfile.TemporaryDirectory() as directory:
            tampered = Path(directory) / "allowlist.json"
            document = GATE.ALLOWLIST.read_text().replace(self.allowed[OWN], "0" * 64, 1)
            tampered.write_text(document)
            self.assertEqual(1, GATE.main(["check", "--allowlist", str(tampered)]))


if __name__ == "__main__":
    unittest.main()
