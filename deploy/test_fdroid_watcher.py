import importlib.util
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
