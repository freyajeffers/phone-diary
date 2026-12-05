import importlib.util
import tempfile
import unittest
from pathlib import Path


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


if __name__ == "__main__":
    unittest.main()
