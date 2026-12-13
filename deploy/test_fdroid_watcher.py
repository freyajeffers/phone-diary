import importlib.util
import json
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock


MODULE_PATH = Path(__file__).with_name("fdroid-watcher.py")
_spec = importlib.util.spec_from_file_location("fdroid_watcher", MODULE_PATH)
assert _spec and _spec.loader
watcher = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(watcher)

SIGNER = "aa" * 32
OTHER_SIGNER = "bb" * 32


def stub_tools(directory: Path, *, package="com.jeffers.phonediary", version_code=2026121301,
               digests=(SIGNER,), v3=True) -> Path:
    """A PATH with an `apksigner` and an `aapt` that say exactly what a test needs."""

    bin_dir = directory / "bin"
    bin_dir.mkdir(parents=True, exist_ok=True)
    signer_lines = "\n".join(
        f"Signer #{index + 1} certificate SHA-256 digest: {digest}"
        for index, digest in enumerate(digests)
    )
    (bin_dir / "apksigner").write_text(
        "#!/bin/sh\n"
        "cat <<'OUT'\n"
        f"Verifies\nVerified using v3 scheme (APK Signature Scheme v3): "
        f"{'true' if v3 else 'false'}\n{signer_lines}\n"
        "OUT\n",
        encoding="utf-8",
    )
    (bin_dir / "aapt").write_text(
        "#!/bin/sh\n"
        f"echo \"package: name='{package}' versionCode='{version_code}' versionName='0.29.0'\"\n",
        encoding="utf-8",
    )
    for name in ("apksigner", "aapt"):
        (bin_dir / name).chmod(0o755)
    return bin_dir


class FdroidWatcherPublicationTest(unittest.TestCase):
    def test_publication_is_an_independent_atomic_copy(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "build.apk"
            repo = root / "repo"
            source.write_bytes(b"first-release")

            destination, changed = watcher.publish_apk(source, repo, "com.example_1.apk")

            self.assertTrue(changed)
            assert destination is not None
            self.assertEqual(source.read_bytes(), destination.read_bytes())
            self.assertNotEqual(source.stat().st_ino, destination.stat().st_ino)

            source.write_bytes(b"rebuilt-release")
            destination, changed = watcher.publish_apk(source, repo, "com.example_1.apk")

            self.assertTrue(changed)
            assert destination is not None
            self.assertEqual(b"rebuilt-release", destination.read_bytes())
            self.assertNotEqual(source.stat().st_ino, destination.stat().st_ino)

            destination, changed = watcher.publish_apk(source, repo, "com.example_1.apk")
            self.assertFalse(changed)
            assert destination is not None
            self.assertNotEqual(source.stat().st_ino, destination.stat().st_ino)


class StagedApkTest(unittest.TestCase):
    """Publication is gated on what the APK itself says, not on a file beside it."""

    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="pd-watcher-staged-"))
        self.staging = self.tmp / "staging"
        self.staging.mkdir()
        self.repo = self.tmp / "repo"
        self.apk = self.staging / "com.jeffers.phonediary_2026121301.apk"
        self.apk.write_bytes(b"release-bytes")
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.patches = [
            mock.patch.object(watcher, "STAGING_DIR", self.staging),
            mock.patch.object(watcher, "REPO_DIR", self.repo),
            mock.patch.object(watcher, "MIN_STABLE_SECONDS", 0),
            mock.patch.object(watcher, "index_repo", return_value=True),
            mock.patch.object(watcher, "mirror_repo", return_value=True),
        ]
        for patch in self.patches:
            patch.start()
            self.addCleanup(patch.stop)
        self.environment = mock.patch.dict(os.environ, {}, clear=False)
        self.environment.start()
        self.addCleanup(self.environment.stop)
        for key in ("FDROID_PINNED_SIGNERS", "FDROID_REQUIRE_SIGNER_PIN"):
            os.environ.pop(key, None)

    def provenance(self, **overrides) -> None:
        data = {
            "package": "com.jeffers.phonediary",
            "versionCode": 2026121301,
            "versionName": "0.29.0",
            "sha256": watcher.sha256_file(self.apk),
            "signerSha256": SIGNER,
            "signatureScheme": "v3",
            "signers": 1,
            "builtFrom": "0" * 40,
            "tool": "tools/build-release.sh",
        }
        data.update(overrides)
        watcher.provenance_path(self.apk).write_text(json.dumps(data), encoding="utf-8")

    def with_tools(self, **kwargs) -> None:
        bin_dir = stub_tools(self.tmp, **kwargs)
        os.environ["PATH"] = f"{bin_dir}{os.pathsep}{os.environ.get('PATH', '')}"

    def test_a_verified_artifact_is_published(self) -> None:
        self.provenance()
        self.with_tools()
        self.assertTrue(watcher.handle_apk(self.apk))
        published = self.repo / "com.jeffers.phonediary_2026121301.apk"
        self.assertTrue(published.is_file())
        self.assertEqual(self.apk.read_bytes(), published.read_bytes())

    def test_a_missing_provenance_file_is_refused(self) -> None:
        self.with_tools()
        self.assertFalse(watcher.handle_apk(self.apk))
        self.assertFalse((self.repo / "com.jeffers.phonediary_2026121301.apk").exists())

    def test_a_hash_that_does_not_match_the_bytes_is_refused(self) -> None:
        self.provenance(sha256="cd" * 32)
        self.with_tools()
        self.assertFalse(watcher.handle_apk(self.apk))

    def test_a_second_signer_is_refused(self) -> None:
        self.provenance()
        self.with_tools(digests=(SIGNER, OTHER_SIGNER))
        self.assertFalse(watcher.handle_apk(self.apk))

    def test_a_signer_that_is_not_the_provenance_signer_is_refused(self) -> None:
        self.provenance()
        self.with_tools(digests=(OTHER_SIGNER,))
        self.assertFalse(watcher.handle_apk(self.apk))

    def test_an_apk_without_the_v3_scheme_is_refused(self) -> None:
        self.provenance()
        self.with_tools(v3=False)
        self.assertFalse(watcher.handle_apk(self.apk))

    def test_a_pinned_signer_that_does_not_match_is_refused(self) -> None:
        self.provenance()
        self.with_tools()
        os.environ["FDROID_PINNED_SIGNERS"] = f"com.jeffers.phonediary={OTHER_SIGNER}"
        self.assertFalse(watcher.handle_apk(self.apk))

    def test_a_matching_pin_publishes(self) -> None:
        self.provenance()
        self.with_tools()
        os.environ["FDROID_PINNED_SIGNERS"] = f"com.jeffers.phonediary={SIGNER.upper()}"
        self.assertTrue(watcher.handle_apk(self.apk))

    def test_an_unpinned_package_is_refused_when_pins_are_required(self) -> None:
        self.provenance()
        self.with_tools()
        os.environ["FDROID_REQUIRE_SIGNER_PIN"] = "1"
        self.assertFalse(watcher.handle_apk(self.apk))

    def test_a_package_that_disagrees_with_the_provenance_is_refused(self) -> None:
        self.provenance()
        self.with_tools(package="com.example.other")
        self.assertFalse(watcher.handle_apk(self.apk))

    def test_an_apk_outside_the_staging_directory_is_ignored(self) -> None:
        elsewhere = self.tmp / "build" / "outputs" / "apk" / "release"
        elsewhere.mkdir(parents=True)
        stray = elsewhere / self.apk.name
        stray.write_bytes(self.apk.read_bytes())
        self.provenance()
        self.with_tools()
        self.assertFalse(watcher.handle_apk(stray))
        self.assertFalse(self.repo.exists())

    def test_an_androidtest_apk_in_staging_is_ignored(self) -> None:
        test_apk = self.staging / "com.jeffers.phonediary_androidTest.apk"
        test_apk.write_bytes(b"test")
        self.with_tools()
        self.assertFalse(watcher.handle_apk(test_apk))

    def test_a_malformed_pin_entry_is_fatal(self) -> None:
        os.environ["FDROID_PINNED_SIGNERS"] = "com.jeffers.phonediary=not-a-digest"
        with self.assertRaises(SystemExit):
            watcher.pinned_signers()


class FdroidWatcherMirrorTest(unittest.TestCase):
    """After a successful index update the watcher has to publish the mirrors.

    A mirror that lags is the failure this hooks into: clients on the mirror keep
    seeing an older signed index, which is a valid repository that silently stops
    updating. The hook must never take the watcher down with it.
    """

    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="pd-watcher-mirror-"))
        self.config = self.tmp / "mirrors.toml"
        self.config.write_text("[repo]\nroot = \"/tmp\"\n", encoding="utf-8")
        self.environment = mock.patch.dict(os.environ, {"FDROID_MIRROR_CONFIG": str(self.config)})
        self.environment.start()

    def tearDown(self) -> None:
        self.environment.stop()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_no_config_means_nothing_to_do(self) -> None:
        os.environ["FDROID_MIRROR_CONFIG"] = str(self.tmp / "absent.toml")
        with mock.patch.object(watcher, "run_cmd") as run_cmd:
            self.assertTrue(watcher.mirror_repo())
        run_cmd.assert_not_called()

    def test_configured_mirrors_are_synced(self) -> None:
        completed = subprocess.CompletedProcess(args=[], returncode=0, stdout="", stderr="")
        with mock.patch.object(watcher, "run_cmd", return_value=completed) as run_cmd:
            self.assertTrue(watcher.mirror_repo())
        command = run_cmd.call_args.args[0]
        self.assertIn("sync", command)
        self.assertIn(str(self.config), command)
        self.assertEqual(str(watcher.FDROID_ROOT), command[command.index("--repo-root") + 1])

    def test_a_failed_mirror_does_not_stop_the_watcher(self) -> None:
        completed = subprocess.CompletedProcess(args=[], returncode=1, stdout="", stderr="bucket refused")
        with mock.patch.object(watcher, "run_cmd", return_value=completed):
            self.assertFalse(watcher.mirror_repo())

    def test_a_timeout_does_not_stop_the_watcher(self) -> None:
        with mock.patch.object(watcher, "run_cmd",
                               side_effect=subprocess.TimeoutExpired(cmd="sync", timeout=1)):
            self.assertFalse(watcher.mirror_repo())


if __name__ == "__main__":
    unittest.main()
