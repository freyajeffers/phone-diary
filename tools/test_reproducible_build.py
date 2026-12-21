"""Tests for tools/reproducible_build.py.

The gate itself takes two Gradle builds, which is too slow for a unit sweep, so these
tests cover the parts that decide the verdict: the tracked-tree export, the signing
block removal (the difference between "the build is reproducible" and "the signature
is randomised"), and the entry-level comparison that names what changed.

Run: python3 tools/test_reproducible_build.py
"""

from __future__ import annotations

import importlib.util
import io
import json
import os
import platform
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest
import unittest.mock as mock
import zipfile
from pathlib import Path

MODULE_PATH = Path(__file__).with_name("reproducible_build.py")
_spec = importlib.util.spec_from_file_location("reproducible_build", MODULE_PATH)
assert _spec and _spec.loader
gate = importlib.util.module_from_spec(_spec)
# dataclasses resolve their module through sys.modules; exec_module alone leaves it out.
sys.modules["reproducible_build"] = gate
_spec.loader.exec_module(gate)


def make_zip(entries: dict[str, bytes]) -> bytes:
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as archive:
        for name, payload in entries.items():
            archive.writestr(name, payload)
    return buffer.getvalue()


def add_signing_block(apk: bytes, signing_payload: bytes) -> bytes:
    """Insert a fake APK Signing Block, the way apksigner does before the central directory."""
    eocd = apk.rfind(b"PK\x05\x06")
    cd_offset = struct.unpack_from("<I", apk, eocd + 16)[0]
    size = len(signing_payload) + 24
    block = (
        struct.pack("<Q", size)
        + signing_payload
        + struct.pack("<Q", size)
        + gate.SIGNING_BLOCK_MAGIC
    )
    payload = bytearray(apk[:cd_offset] + block + apk[cd_offset:])
    new_eocd = eocd + len(block)
    struct.pack_into("<I", payload, new_eocd + 16, cd_offset + len(block))
    return bytes(payload)


class SigningBlockTest(unittest.TestCase):
    def setUp(self) -> None:
        self.zip = make_zip({"classes.dex": b"dex", "AndroidManifest.xml": b"manifest",
                             "META-INF/com/android/build/gradle/app-metadata.properties": b"v=1"})

    def test_strip_restores_the_unsigned_zip_exactly(self) -> None:
        signed = add_signing_block(self.zip, b"signature-pairs")
        self.assertEqual(gate.strip_signing_block(signed), self.zip)

    def test_signature_randomness_is_not_a_reproducibility_failure(self) -> None:
        # Two builds of the same content signed separately: the signature bytes differ
        # (RSASSA-PSS salt), the unsigned APK does not.
        first = add_signing_block(self.zip, b"signature-one")
        second = add_signing_block(self.zip, b"signature-two")
        with tempfile.TemporaryDirectory() as directory:
            a, b = Path(directory, "a.apk"), Path(directory, "b.apk")
            a.write_bytes(first)
            b.write_bytes(second)
            comparison = gate.compare_artifacts(a, b)
        self.assertTrue(comparison.unsigned_identical)
        self.assertFalse(comparison.signed_identical)
        self.assertTrue(comparison.reproducible)
        self.assertIn("RSASSA-PSS", " ".join(comparison.notes))

    def test_unsigned_zip_is_unchanged(self) -> None:
        self.assertEqual(gate.strip_signing_block(self.zip), self.zip)

    def test_non_zip_is_not_stripped(self) -> None:
        self.assertEqual(gate.strip_signing_block(b"not an apk"), b"not an apk")


class ComparisonTest(unittest.TestCase):
    def _compare(self, a_entries: dict[str, bytes], b_entries: dict[str, bytes]):
        with tempfile.TemporaryDirectory() as directory:
            a, b = Path(directory, "a.apk"), Path(directory, "b.apk")
            a.write_bytes(make_zip(a_entries))
            b.write_bytes(make_zip(b_entries))
            return gate.compare_artifacts(a, b)

    def test_identical_archives_pass(self) -> None:
        comparison = self._compare({"classes.dex": b"same"}, {"classes.dex": b"same"})
        self.assertTrue(comparison.reproducible)
        self.assertTrue(comparison.unsigned_identical)
        self.assertEqual(comparison.changed, [])

    def test_changed_entry_fails_and_names_the_entry(self) -> None:
        comparison = self._compare(
            {"classes.dex": b"one", "res/values.xml": b"a"},
            {"classes.dex": b"two", "res/values.xml": b"a"},
        )
        self.assertFalse(comparison.reproducible)
        self.assertEqual([entry.name for entry, _ in comparison.changed], ["classes.dex"])

    def test_extra_entry_fails(self) -> None:
        comparison = self._compare({"classes.dex": b"same"}, {"classes.dex": b"same", "extra": b"x"})
        self.assertFalse(comparison.reproducible)
        self.assertEqual(comparison.only_in_b, ["extra"])

    def test_container_only_difference_is_still_a_failure(self) -> None:
        # Same built entries, different ZIP layout (stored vs deflated): a third party
        # hashing the unsigned APK would get a different number, so this must fail.
        buffer = io.BytesIO()
        with zipfile.ZipFile(buffer, "w", zipfile.ZIP_STORED) as archive:
            archive.writestr("classes.dex", b"same")
        with tempfile.TemporaryDirectory() as directory:
            a, b = Path(directory, "a.apk"), Path(directory, "b.apk")
            a.write_bytes(make_zip({"classes.dex": b"same"}))
            b.write_bytes(buffer.getvalue())
            comparison = gate.compare_artifacts(a, b)
        self.assertFalse(comparison.reproducible)
        self.assertEqual(comparison.changed, [])

    def test_non_zip_bytes_compare_as_opaque(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            a, b = Path(directory, "a.bin"), Path(directory, "b.bin")
            a.write_bytes(b"one")
            b.write_bytes(b"one")
            self.assertTrue(gate.compare_artifacts(a, b).reproducible)
            b.write_bytes(b"two")
            self.assertFalse(gate.compare_artifacts(a, b).reproducible)


class TrackedTreeTest(unittest.TestCase):
    def test_exports_edits_but_not_untracked_files(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory, "repo")
            root.mkdir()
            subprocess.run(["git", "init", "--quiet", str(root)], check=True)
            (root / "tracked.txt").write_text("one\n", encoding="utf-8")
            (root / "sub").mkdir()
            (root / "sub/nested.txt").write_text("nested\n", encoding="utf-8")
            subprocess.run(["git", "-C", str(root), "add", "."], check=True)
            subprocess.run(["git", "-C", str(root), "-c", "user.name=t", "-c", "user.email=t@t",
                            "commit", "--quiet", "-m", "init"], check=True)
            (root / "tracked.txt").write_text("two\n", encoding="utf-8")
            (root / "untracked.txt").write_text("never\n", encoding="utf-8")

            destination = Path(directory, "copy")
            gate.export_tracked_tree(root, destination)

            self.assertEqual((destination / "tracked.txt").read_text(encoding="utf-8"), "two\n")
            self.assertEqual((destination / "sub/nested.txt").read_text(encoding="utf-8"), "nested\n")
            self.assertFalse((destination / "untracked.txt").exists())
            self.assertFalse((destination / ".tree.tar").exists())


class DiffoscopeTest(unittest.TestCase):
    """The requirement is a precondition: it must bite before the builds, not after."""

    def test_off_never_resolves(self) -> None:
        self.assertIsNone(gate.diffoscope_command("off"))

    def test_require_fails_when_the_tool_is_absent(self) -> None:
        with mock.patch.object(gate.shutil, "which", return_value=None):
            with self.assertRaises(gate.GateError):
                gate.diffoscope_command("require")

    def test_auto_without_a_tool_is_not_an_error(self) -> None:
        with mock.patch.object(gate.shutil, "which", return_value=None):
            self.assertIsNone(gate.diffoscope_command("auto"))

    def test_auto_never_downloads_a_tool(self) -> None:
        """A present `uv` must not turn into an unpinned fetch of diffoscope."""

        def which(name: str) -> str | None:
            return "/usr/bin/uv" if name == "uv" else None

        with mock.patch.object(gate.shutil, "which", side_effect=which):
            self.assertIsNone(gate.diffoscope_command("auto"))

    def test_require_names_the_distribution_package(self) -> None:
        with mock.patch.object(gate.shutil, "which", return_value=None):
            with self.assertRaises(gate.GateError) as raised:
                gate.diffoscope_command("require")
        self.assertIn("apt-get", str(raised.exception))

    def test_a_present_tool_is_used_directly(self) -> None:
        def which(name: str) -> str | None:
            return "/usr/bin/diffoscope" if name == "diffoscope" else None

        with mock.patch.object(gate.shutil, "which", side_effect=which):
            self.assertEqual(gate.diffoscope_command("require"), ["diffoscope"])

    def test_a_missing_tool_is_reported_in_the_record(self) -> None:
        result = gate.diffoscope_excerpt(
            Path("a.apk"), Path("b.apk"), Path("report.txt"), None
        )
        self.assertIsNone(result["command"])
        self.assertIn("entry diff", result["note"])

    def test_the_pinned_version_is_accepted(self) -> None:
        gate.check_diffoscope_pin(f"diffoscope {gate.DIFFOSCOPE_VERSION}")

    def test_any_other_version_is_refused(self) -> None:
        """A pin nobody checks is a comment: 249 is what the runner had, 342 is what pip serves."""
        for version in ("diffoscope 249", "diffoscope 342", "diffoscope 259.1", "something else"):
            with self.subTest(version=version):
                with self.assertRaises(gate.GateError):
                    gate.check_diffoscope_pin(version)

    def test_no_version_at_all_is_refused(self) -> None:
        with self.assertRaises(gate.GateError):
            gate.check_diffoscope_pin(None)

    def test_the_version_number_is_read_from_the_banner(self) -> None:
        self.assertEqual(gate.diffoscope_version_number("diffoscope 259"), "259")
        self.assertEqual(gate.diffoscope_version_number("diffoscope 259.1"), "259.1")
        self.assertIsNone(gate.diffoscope_version_number(""))

    def test_the_pin_names_hashed_packages(self) -> None:
        """The installer and the version check have to agree on one pin."""
        self.assertRegex(gate.DIFFOSCOPE_VERSION, r"^\d+(\.\d+)*$")
        self.assertTrue(gate.DIFFOSCOPE_PACKAGES)
        for package, digest in gate.DIFFOSCOPE_PACKAGES.items():
            with self.subTest(package=package):
                self.assertRegex(package, r"^diffoscope(-minimal)?$")
                self.assertRegex(digest, r"^[0-9a-f]{64}$")


class CommandTest(unittest.TestCase):
    def test_build_command_pins_every_input(self) -> None:
        arguments = gate.gradle_arguments("2000000001", Path("/tmp/state"))
        joined = " ".join(arguments)
        self.assertIn("-PpdVersionCode=2000000001", joined)
        self.assertIn("-PpdBuildStateFile=/tmp/state", joined)
        self.assertIn("-PpdSupabaseUrl=https://", joined)
        self.assertIn("-PpdPortalUrl=https://", joined)
        self.assertIn("--no-build-cache", joined)
        self.assertIn("--no-configuration-cache", joined)
        self.assertIn(":app:assembleRelease", joined)
        # The release configuration refuses an empty backend URL or anon key. Supplying
        # them here is what makes the gate runnable on a machine that has no release.env
        # (CI) without one that has it building against a real backend.
        self.assertIn("-PpdSupabaseUrl=", joined)
        self.assertIn("-PpdAnonKey=", joined)
        self.assertNotIn(os.environ.get("PD_SUPABASE_URL", "\0"), joined)

    def test_plan_is_printable_without_building(self) -> None:
        self.assertEqual(gate.main(["--print-plan"]), 0)

    def test_compare_cli_exit_codes(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            a, b, c = (Path(directory, name) for name in ("a.apk", "b.apk", "c.apk"))
            a.write_bytes(make_zip({"classes.dex": b"same"}))
            b.write_bytes(make_zip({"classes.dex": b"same"}))
            c.write_bytes(make_zip({"classes.dex": b"different"}))
            self.assertEqual(gate.main(["--compare", str(a), str(b), "--diffoscope", "off"]), 0)
            self.assertEqual(gate.main(["--compare", str(a), str(c), "--diffoscope", "off"]), 1)

    def test_compare_writes_a_record(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            a, b = Path(directory, "a.apk"), Path(directory, "b.apk")
            a.write_bytes(make_zip({"classes.dex": b"one"}))
            b.write_bytes(make_zip({"classes.dex": b"two"}))
            record = Path(directory, "record.json")
            self.assertEqual(
                gate.main(["--compare", str(a), str(b), "--diffoscope", "off", "--json", str(record)]),
                1,
            )
            document = json.loads(record.read_text(encoding="utf-8"))
            self.assertFalse(document["reproducible"])
            self.assertEqual(document["changed_entries"], ["classes.dex"])


class JavaHomeTest(unittest.TestCase):
    def test_explicit_java_home_is_honoured(self) -> None:
        keytool = shutil.which("keytool")
        if not keytool:
            self.skipTest("keytool is not installed")
        resolved = gate.resolve_java_home(str(Path(keytool).parent.parent))
        self.assertTrue((resolved / "bin" / "keytool").is_file())

    def test_a_missing_explicit_java_home_is_an_error(self) -> None:
        with self.assertRaises(gate.GateError):
            gate.resolve_java_home("/nonexistent/jdk")

    def test_an_emulated_jdk_is_not_chosen_over_the_native_one(self) -> None:
        # Only meaningful where several JDKs are installed side by side. CI has one
        # (setup-java), so there is nothing to choose between and nothing to prove.
        suffix = {"aarch64": "arm64", "x86_64": "amd64"}.get(platform.machine())
        installed = [path for path in Path("/usr/lib/jvm").glob("java-17*")
                     if (path / "bin" / "keytool").is_file()]
        if not suffix or not installed:
            self.skipTest("no /usr/lib/jvm JDK 17 to choose between")
        resolved = gate.resolve_java_home(None)
        self.assertTrue(resolved.name.endswith(suffix), f"chose {resolved} on {platform.machine()}")


if __name__ == "__main__":
    unittest.main(verbosity=2)
