"""Tests for the F-Droid mirror tool and its failover check.

These build a small but genuinely signed repository in a temporary directory:
``entry.jar`` is JAR-signed with a throwaway keystore (``jarsigner``), and the index
carries real SHA-256 digests of real files. That makes the verification path testable
without a release key, a bucket or a network.

Run: python3 deploy/test_fdroid_mirror.py
"""

from __future__ import annotations

import functools
import http.server
import importlib.util
import json
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import unittest
import zipfile
from pathlib import Path
from urllib.parse import unquote

MODULE_PATH = Path(__file__).with_name("fdroid-mirror.py")
_spec = importlib.util.spec_from_file_location("fdroid_mirror", MODULE_PATH)
assert _spec and _spec.loader
mirror = importlib.util.module_from_spec(_spec)
# dataclasses resolve their module through sys.modules; exec_module alone leaves it out.
sys.modules["fdroid_mirror"] = mirror
_spec.loader.exec_module(mirror)

PACKAGE = "com.jeffers.phonediary"
KEY_PASSWORD = "mirror-test-only"
BRANCH = "gh-pages"


def have(tool: str) -> bool:
    return shutil.which(tool) is not None


def make_keystore(path: Path) -> None:
    subprocess.run(
        ["keytool", "-genkeypair", "-keystore", str(path), "-storetype", "PKCS12",
         "-alias", "repo", "-keyalg", "RSA", "-keysize", "2048", "-validity", "365",
         "-storepass", KEY_PASSWORD, "-keypass", KEY_PASSWORD,
         "-dname", "CN=Test F-Droid repo, C=US"],
        check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )


def make_repo(root: Path, versions: tuple[int, ...] = (1, 2), sign: bool = True) -> Path:
    """A minimal but correctly signed repository: index-v2.json + entry.json + entry.jar."""
    repo = root / "repo"
    (repo / "icons").mkdir(parents=True, exist_ok=True)
    (repo / "icons/icon.png").write_bytes(b"\x89PNG\r\n\x1a\n" + b"icon")
    rows = {}
    for version in versions:
        payload = f"apk-{version}-".encode() + bytes([version]) * 4096
        name = f"{PACKAGE}_{version}.apk"
        (repo / name).write_bytes(payload)
        rows[str(version)] = {
            "file": {"name": f"/{name}", "sha256": mirror.sha256_bytes(payload), "size": len(payload)},
            "manifest": {"versionCode": version, "versionName": "0.0.1",
                         "signer": {"sha256": ["ab" * 32]}},
        }
    index = {
        "repo": {"name": {"en-US": "test"}, "icon": {"en-US": {
            "name": "/icons/icon.png",
            "sha256": mirror.sha256_file(repo / "icons/icon.png"),
            "size": (repo / "icons/icon.png").stat().st_size,
        }}},
        "packages": {PACKAGE: {"versions": rows}},
    }
    index_path = repo / "index-v2.json"
    index_path.write_text(json.dumps(index), encoding="utf-8")
    entry = {"timestamp": 1, "version": 20002,
             "index": {"name": "/index-v2.json", "sha256": mirror.sha256_file(index_path),
                       "size": index_path.stat().st_size}}
    # `fdroid update` writes entry.json next to the signed entry.jar; keep the fixture
    # faithful to that, because the publish order has to put it second to last.
    (repo / "entry.json").write_text(json.dumps(entry), encoding="utf-8")
    with zipfile.ZipFile(repo / "entry.jar", "w") as archive:
        archive.writestr("entry.json", json.dumps(entry))
    if sign:
        keystore = root / "repo-test.p12"
        make_keystore(keystore)
        subprocess.run(
            ["jarsigner", "-keystore", str(keystore), "-storepass", KEY_PASSWORD,
             str(repo / "entry.jar"), "repo"],
            check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )
    return root


def serve(directory: Path) -> tuple[http.server.ThreadingHTTPServer, str]:
    handler = functools.partial(http.server.SimpleHTTPRequestHandler, directory=str(directory))
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server, f"http://127.0.0.1:{server.server_address[1]}"


def free_port() -> int:
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


class OriginVerificationTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="pd-mirror-test-"))
        self.root = make_repo(self.tmp)

    def tearDown(self) -> None:
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_signed_repository_verifies(self) -> None:
        origin = mirror.verify_origin(self.root)
        self.assertEqual(origin.index_name, "/index-v2.json")
        self.assertEqual(len(origin.files), 3)  # two APKs and the icon

    def test_modified_apk_is_refused(self) -> None:
        apk = self.root / f"repo/{PACKAGE}_2.apk"
        apk.write_bytes(apk.read_bytes() + b"tampered")
        with self.assertRaises(mirror.MirrorError):
            mirror.verify_origin(self.root)

    def test_modified_index_is_refused(self) -> None:
        index = self.root / "repo/index-v2.json"
        index.write_text(index.read_text(encoding="utf-8") + " ", encoding="utf-8")
        with self.assertRaises(mirror.MirrorError):
            mirror.verify_origin(self.root)

    def test_missing_apk_is_refused(self) -> None:
        (self.root / f"repo/{PACKAGE}_1.apk").unlink()
        with self.assertRaises(mirror.MirrorError):
            mirror.verify_origin(self.root)

    def test_unsigned_entry_jar_is_refused(self) -> None:
        unsigned = make_repo(self.tmp / "unsigned", sign=False)
        with self.assertRaises(mirror.MirrorError):
            mirror.verify_origin(unsigned)

    def test_a_corrupt_entry_jar_is_refused(self) -> None:
        (self.root / "repo/entry.jar").write_bytes(b"not a jar at all")
        with self.assertRaises(mirror.MirrorError):
            mirror.verify_origin(self.root)

    def test_require_signer_pins_the_certificate(self) -> None:
        mirror.verify_origin(self.root, require_signer="AB" * 32)
        with self.assertRaises(mirror.MirrorError):
            mirror.verify_origin(self.root, require_signer="cd" * 32)


class PublishOrderTest(unittest.TestCase):
    def test_entry_jar_is_written_last(self) -> None:
        tmp = Path(tempfile.mkdtemp(prefix="pd-mirror-order-"))
        try:
            origin = mirror.verify_origin(make_repo(tmp))
            plan = mirror.publish_plan(origin)
            names = [item.name for item in plan]
            self.assertEqual(names[-1], "/entry.jar")
            self.assertEqual(names[-2], "/entry.json")
            self.assertEqual(names[-3], "/index-v2.json")
            self.assertTrue(all(not name.startswith("/META-INF") for name in names))
        finally:
            shutil.rmtree(tmp, ignore_errors=True)


class DirMirrorTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="pd-mirror-dir-"))
        self.root = make_repo(self.tmp / "origin")

    def tearDown(self) -> None:
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_sync_copies_every_file_and_verifies_it(self) -> None:
        target = self.tmp / "mirror"
        config = mirror.Config(repo_root=self.root, state=self.tmp / "state.json",
                               package=PACKAGE,
                               mirrors=[mirror.Mirror(name="disk", kind="dir", path=str(target))])
        self.assertEqual(mirror.sync(config), 0)
        origin = mirror.verify_origin(self.root)
        for item in mirror.publish_plan(origin):
            self.assertEqual(mirror.sha256_file(target / item.key), item.sha256)
        state = json.loads((self.tmp / "state.json").read_text(encoding="utf-8"))
        self.assertEqual(state["mirrors"][0]["status"], "ok")
        self.assertEqual(state["mirrors"][0]["verified"], len(mirror.publish_plan(origin)))

    def test_second_sync_is_a_no_op(self) -> None:
        target = self.tmp / "mirror"
        config = mirror.Config(repo_root=self.root, state=self.tmp / "state.json",
                               package=PACKAGE,
                               mirrors=[mirror.Mirror(name="disk", kind="dir", path=str(target))])
        self.assertEqual(mirror.sync(config), 0)
        self.assertEqual(mirror.sync(config), 0)
        state = json.loads((self.tmp / "state.json").read_text(encoding="utf-8"))
        self.assertEqual(state["mirrors"][0]["changed"], 0)

    def test_a_tampered_mirror_fails_the_read_back_probe(self) -> None:
        target = self.tmp / "mirror"
        config = mirror.Config(repo_root=self.root, state=self.tmp / "state.json",
                               package=PACKAGE,
                               mirrors=[mirror.Mirror(name="disk", kind="dir", path=str(target))])
        mirror.sync(config)
        apk = target / f"{PACKAGE}_2.apk"
        apk.write_bytes(b"corrupted")
        health = mirror.probe(config.mirrors[0], PACKAGE, 2)
        self.assertFalse(health.healthy)
        self.assertTrue(health.entry)
        self.assertTrue(health.index)
        self.assertIn("sha256", health.error)

    def test_a_mirror_serving_a_corrupt_entry_jar_is_unhealthy(self) -> None:
        target = self.tmp / "mirror"
        config = mirror.Config(repo_root=self.root, state=self.tmp / "state.json",
                               package=PACKAGE,
                               mirrors=[mirror.Mirror(name="disk", kind="dir", path=str(target))])
        mirror.sync(config)
        (target / "entry.jar").write_bytes(b"not a jar at all")
        health = mirror.probe(config.mirrors[0], PACKAGE, 1)
        self.assertFalse(health.healthy)
        self.assertFalse(health.entry)
        self.assertIn("entry.jar", health.error)


class GitMirrorTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="pd-mirror-git-"))
        self.root = make_repo(self.tmp / "origin")
        self.remote = self.tmp / "remote.git"
        subprocess.run(["git", "init", "--bare", "--quiet", str(self.remote)], check=True)

    def tearDown(self) -> None:
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_sync_publishes_an_orphan_branch_and_reads_it_back(self) -> None:
        config = mirror.Config(repo_root=self.root, state=self.tmp / "state.json",
                               package=PACKAGE,
                               mirrors=[mirror.Mirror(name="pages", kind="git",
                                                      repo=str(self.remote), branch=BRANCH)])
        self.assertEqual(mirror.sync(config), 0)
        checkout = self.tmp / "checkout"
        subprocess.run(["git", "clone", "--quiet", "--branch", BRANCH, str(self.remote),
                        str(checkout)], check=True)
        for item in mirror.publish_plan(mirror.verify_origin(self.root)):
            self.assertEqual(mirror.sha256_file(checkout / item.key), item.sha256)
        self.assertEqual(mirror.sync(config), 0)
        state = json.loads((self.tmp / "state.json").read_text(encoding="utf-8"))
        self.assertEqual(state["mirrors"][0]["changed"], 0)

    def test_unreachable_remote_fails_the_mirror_not_the_sync(self) -> None:
        config = mirror.Config(repo_root=self.root, state=self.tmp / "state.json",
                               package=PACKAGE,
                               mirrors=[mirror.Mirror(name="pages", kind="git",
                                                      repo=str(self.tmp / "absent.git"),
                                                      branch=BRANCH)])
        self.assertEqual(mirror.sync(config), 1)
        state = json.loads((self.tmp / "state.json").read_text(encoding="utf-8"))
        self.assertEqual(state["mirrors"][0]["status"], "failed")


@unittest.skipUnless(have("rclone"), "rclone is not installed")
class RcloneMirrorTest(unittest.TestCase):
    def test_local_backend_sync_and_read_back(self) -> None:
        tmp = Path(tempfile.mkdtemp(prefix="pd-mirror-rclone-"))
        try:
            root = make_repo(tmp / "origin")
            target = tmp / "bucket"
            config = mirror.Config(repo_root=root, state=tmp / "state.json", package=PACKAGE,
                                   mirrors=[mirror.Mirror(name="r2", kind="rclone",
                                                          remote=f":local:{target}")])
            self.assertEqual(mirror.sync(config), 0)
            for item in mirror.publish_plan(mirror.verify_origin(root)):
                self.assertEqual(mirror.sha256_file(target / item.key), item.sha256)
        finally:
            shutil.rmtree(tmp, ignore_errors=True)


class FailoverTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="pd-mirror-failover-"))
        self.primary = make_repo(self.tmp / "primary")
        self.secondary = make_repo(self.tmp / "secondary")
        self.servers: list[http.server.ThreadingHTTPServer] = []

    def tearDown(self) -> None:
        for server in self.servers:
            server.shutdown()
            server.server_close()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _serve(self, root: Path) -> str:
        server, url = serve(root / "repo")
        self.servers.append(server)
        return url

    def _config(self, *urls: str):
        return mirror.Config(
            repo_root=self.primary, state=self.tmp / "state.json", package=PACKAGE,
            mirrors=[mirror.Mirror(name=f"m{index}", kind="dir", base_url=url)
                     for index, url in enumerate(urls)],
        )

    def test_one_healthy_mirror_is_enough(self) -> None:
        good = self._serve(self.primary)
        dead = f"http://127.0.0.1:{free_port()}/"
        self.assertEqual(mirror.check(self._config(dead, good), downloads=1, require_all=False), 0)
        self.assertEqual(mirror.check(self._config(dead, good), downloads=1, require_all=True), 3)

    def test_no_healthy_mirror_fails(self) -> None:
        dead = f"http://127.0.0.1:{free_port()}/"
        self.assertEqual(mirror.check(self._config(dead, dead), downloads=1, require_all=False), 3)

    def test_a_tampered_mirror_is_not_healthy(self) -> None:
        good = self._serve(self.primary)
        bad_root = self.tmp / "secondary"
        (bad_root / f"repo/{PACKAGE}_2.apk").write_bytes(b"not the published apk")
        bad = self._serve(bad_root)
        self.assertEqual(mirror.check(self._config(bad), downloads=2, require_all=False), 3)
        self.assertEqual(mirror.check(self._config(bad, good), downloads=2, require_all=False), 0)

    def test_health_record_names_each_mirror(self) -> None:
        good = self._serve(self.primary)
        record = self.tmp / "health.json"
        mirror.check(self._config(good), downloads=1, require_all=True, json_path=record)
        document = json.loads(record.read_text(encoding="utf-8"))
        self.assertTrue(document["healthy"])
        self.assertEqual(document["mirrors"][0]["entry_jar"], True)
        self.assertEqual(document["mirrors"][0]["index"], True)
        self.assertEqual(document["mirrors"][0]["artifacts_checked"], 3)  # two APKs and the icon


class ConfigTest(unittest.TestCase):
    def test_missing_kind_is_rejected(self) -> None:
        tmp = Path(tempfile.mkdtemp(prefix="pd-mirror-config-"))
        try:
            config = tmp / "mirrors.toml"
            config.write_text('[[mirrors]]\nname = "x"\nkind = "ftp"\n', encoding="utf-8")
            with self.assertRaises(mirror.MirrorError):
                mirror.load_config(config, tmp, None)
        finally:
            shutil.rmtree(tmp, ignore_errors=True)

    def test_example_config_parses(self) -> None:
        example = MODULE_PATH.with_name("mirrors.example.toml")
        loaded = mirror.load_config(example, Path("/nonexistent"), None)
        self.assertGreaterEqual(len(loaded.mirrors), 2)
        self.assertIn("dir", {entry.kind for entry in loaded.mirrors})


if __name__ == "__main__":
    unittest.main(verbosity=2)
