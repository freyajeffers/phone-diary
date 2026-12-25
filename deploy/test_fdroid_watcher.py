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

# The exact text `apksigner verify --print-certs --verbose` produced for this project's
# published APK on build-tools 37.0.0, including the `public key SHA-256 digest` line that a
# loose parser would mistake for the signer. The parser is pinned to the real output, not to
# a hand-written approximation of it: the previous fixture emitted a `Signer #1` label the
# tool never prints for a v2/v3-only artifact, which is how the parser came to be anchored
# on a line a release never produces.
REAL_REPORT = """\
Verifies
Verified using v1 scheme (JAR signing): false
Verified using v2 scheme (APK Signature Scheme v2): true
Verified using v3 scheme (APK Signature Scheme v3): true
Verified using v3.1 scheme (APK Signature Scheme v3.1): false
Verified using v4 scheme (APK Signature Scheme v4): false
Number of signers: 1
V2 Signer: certificate DN: CN=Phone Diary, O=Freya Jeffers, C=US
V2 Signer: certificate SHA-256 digest: 4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723
V3.0 Signer: certificate SHA-256 digest: 4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723
V3.0 Signer: public key SHA-256 digest: 0000000000000000000000000000000000000000000000000000000000000000
"""
RELEASE_KEY = "4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723"


def stub_tools(directory: Path, *, package="com.jeffers.phonediary", version_code=2026121301,
               digests=(SIGNER,), v3=True) -> Path:
    """A PATH with an `apksigner` and an `aapt` that say exactly what a test needs.

    The signer lines use the labels the real tool prints: a v2/v3-only APK is reported as
    `V2 Signer:` / `V3.0 Signer:`, and `Signer #N:` only appears on a v1 multi-signer
    archive. An earlier version of this stub emitted `Signer #1 …` for everything, which is
    precisely how the watcher's parser came to be anchored on a label a release never
    produces — the fixture agreed with the code instead of with the tool.
    """

    bin_dir = directory / "bin"
    bin_dir.mkdir(parents=True, exist_ok=True)
    if len(digests) == 1:
        signer_lines = "\n".join(
            f"{label} Signer: certificate SHA-256 digest: {digests[0]}"
            for label in ("V2", "V3.0")
        )
    else:
        signer_lines = "\n".join(
            f"Signer #{index + 1} certificate SHA-256 digest: {digest}"
            for index, digest in enumerate(digests)
        )
    (bin_dir / "apksigner").write_text(
        f"""#!/bin/sh
verbose=0
for arg in "$@"; do [ "$arg" = "--verbose" ] && verbose=1; done
cat <<'OUT'
Verifies
Number of signers: {len(digests)}
{signer_lines}
V3.0 Signer: public key SHA-256 digest: {"cc" * 32}
OUT
# `--verbose` is what prints the scheme lines: `verify --print-certs` alone names the
# signers and says nothing about which schemes verified, so a gate that omits the flag reads
# every v3 APK as unsigned. The stub behaves the same way, which is what makes the fixture
# able to catch that mistake.
# The real tool exits 0 whether or not the scheme lines are asked for; the trailing
# `[ … ] &&` would otherwise return 1 without `--verbose` and the stub would look like a
# refused APK.
[ "$verbose" = 1 ] && echo "Verified using v3 scheme (APK Signature Scheme v3): {"true" if v3 else "false"}"
exit 0
""",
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
            self.assertEqual(sorted(p.name for p in repo.iterdir()), ["com.example_1.apk"])

    def test_a_published_version_code_is_immutable(self):
        """A second artifact under the same published name is refused, not swapped in (R3-06).

        Replacing a published file is how a release changes under clients that already
        pinned its hash, so the watcher refuses and the fix is a versionCode bump.
        """
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "build.apk"
            repo = root / "repo"
            source.write_bytes(b"first-release")
            destination, _ = watcher.publish_apk(source, repo, "com.example_1.apk")
            assert destination is not None

            source.write_bytes(b"rebuilt-release")
            with mock.patch.object(watcher, "log") as logged:
                refused, changed = watcher.publish_apk(source, repo, "com.example_1.apk")

            self.assertIsNone(refused, "a differing hash must not be published over the other")
            self.assertFalse(changed)
            self.assertEqual(b"first-release", destination.read_bytes(), "the published file stands")
            self.assertTrue(
                any("REFUSED-OVERWRITE" in str(call.args[0]) for call in logged.call_args_list),
                logged.call_args_list,
            )
            self.assertEqual(
                sorted(p.name for p in repo.iterdir()),
                ["com.example_1.apk"],
                "a refused publish must not leave a temporary file behind",
            )

    def test_republishing_identical_bytes_is_a_no_op(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "build.apk"
            repo = root / "repo"
            source.write_bytes(b"first-release")
            destination, _ = watcher.publish_apk(source, repo, "com.example_1.apk")
            assert destination is not None
            published_inode = destination.stat().st_ino

            same, changed = watcher.publish_apk(source, repo, "com.example_1.apk")

            self.assertIsNotNone(same)
            self.assertFalse(changed, "the same bytes are already published; nothing re-indexes")
            self.assertEqual(published_inode, destination.stat().st_ino)

    def test_a_hard_link_to_the_published_file_is_a_no_op(self):
        """The real ingest path hard-links the artifact; that must not read as a new file."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "build.apk"
            repo = root / "repo"
            repo.mkdir()
            source.write_bytes(b"first-release")
            os.link(source, repo / "com.example_1.apk")

            destination, changed = watcher.publish_apk(source, repo, "com.example_1.apk")

            self.assertIsNotNone(destination)
            self.assertFalse(changed)


class RealApksignerOutputTest(unittest.TestCase):
    """The parser, against the output the tool actually prints (R10-SC-02)."""

    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="pd-watcher-real-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        bin_dir = self.tmp / "bin"
        bin_dir.mkdir()
        stub = bin_dir / "apksigner"
        stub.write_text("#!/bin/sh\ncat <<'OUT'\n" + REAL_REPORT + "OUT\n", encoding="utf-8")
        stub.chmod(0o755)
        self.apk = self.tmp / "artifact.apk"
        self.apk.write_bytes(b"x")
        self.environment = mock.patch.dict(
            os.environ, {"PATH": f"{bin_dir}{os.pathsep}{os.environ.get('PATH', '')}"}
        )
        self.environment.start()
        self.addCleanup(self.environment.stop)

    def test_two_scheme_lines_are_one_signer(self) -> None:
        self.assertEqual([RELEASE_KEY], watcher.signer_digests(self.apk))

    def test_the_public_key_digest_is_not_read_as_the_signer(self) -> None:
        self.assertNotIn("00" * 32, watcher.signer_digests(self.apk))

    def test_a_v3_verification_is_recognised(self) -> None:
        self.assertTrue(watcher.has_v3_signature(self.apk))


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

    def test_a_production_pin_that_disagrees_with_the_allowlist_is_fatal(self) -> None:
        """The host's pin file and the pipeline's allowlist are one statement."""
        allowlist = self.tmp / "signing-allowlist.json"
        allowlist.write_text(
            json.dumps(
                {"schema": "pd-signing-allowlist-v1", "packages": {"com.jeffers.phonediary": "a" * 64}}
            )
        )
        os.environ["FDROID_PINNED_SIGNERS"] = "com.jeffers.phonediary=" + "b" * 64
        os.environ["FDROID_SIGNING_ALLOWLIST"] = str(allowlist)
        os.environ["PD_ENV"] = "production"
        with self.assertRaises(SystemExit):
            watcher.pinned_signers()
        # The same pin as the allowlist is accepted.
        os.environ["FDROID_PINNED_SIGNERS"] = "com.jeffers.phonediary=" + "a" * 64
        self.assertEqual({"com.jeffers.phonediary": "a" * 64}, watcher.pinned_signers())
        # In dev the allowlist is not consulted: a developer tree has its own key.
        os.environ["PD_ENV"] = "dev"
        os.environ["FDROID_PINNED_SIGNERS"] = "com.jeffers.phonediary=" + "b" * 64
        self.assertEqual({"com.jeffers.phonediary": "b" * 64}, watcher.pinned_signers())


class ProductionReleaseGateTest(unittest.TestCase):
    """`PD_ENV=production` publishing: no developer trees, clean-CI evidence only (KB-W12-02D)."""

    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="pd-watcher-prod-"))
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
        self.environment = mock.patch.dict(
            os.environ,
            {"PD_ENV": "production", "FDROID_PINNED_SIGNERS": f"com.jeffers.phonediary={SIGNER}"},
        )
        self.environment.start()
        self.addCleanup(self.environment.stop)
        os.environ.pop("FDROID_REQUIRE_SIGNER_PIN", None)

    def provenance(self) -> None:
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
        watcher.provenance_path(self.apk).write_text(json.dumps(data), encoding="utf-8")

    def evidence_fields(self) -> dict[str, str]:
        return {
            "schema": "pd-release-evidence-v1",
            "package": "com.jeffers.phonediary",
            "versionName": "0.29.0",
            "versionCode": "2026121301",
            "apkSha256": watcher.sha256_file(self.apk),
            "signerSha256": SIGNER,
            "commit": "1" * 40,
            "source": "clean-ci",
            "reproducible": "verified",
            "runUrl": "https://github.com/freyajeffers/phone-diary/actions/runs/123456789",
            "builtAt": "2026-12-14T18:00:00Z",
        }

    def write_evidence(self, text: str | None = None, **overrides: str) -> Path:
        fields = self.evidence_fields()
        fields.update(overrides)
        body = text if text is not None else "\n".join(f"{k}: {v}" for k, v in fields.items()) + "\n"
        path = self.staging / "release-evidence-v0.29.0.txt"
        path.write_text(body, encoding="utf-8")
        return path

    def with_tools(self) -> None:
        bin_dir = stub_tools(self.tmp)
        os.environ["PATH"] = f"{bin_dir}{os.pathsep}{os.environ.get('PATH', '')}"

    def test_production_publishes_a_verified_clean_ci_artifact_with_evidence(self) -> None:
        self.provenance()
        self.write_evidence()
        self.with_tools()
        self.assertTrue(watcher.handle_apk(self.apk))
        self.assertTrue((self.repo / "com.jeffers.phonediary_2026121301.apk").is_file())

    def test_production_refuses_an_artifact_with_no_release_evidence(self) -> None:
        self.provenance()
        self.with_tools()
        self.assertFalse(watcher.handle_apk(self.apk))
        self.assertFalse(self.repo.exists())

    def test_production_refuses_a_symlinked_evidence_file(self) -> None:
        self.provenance()
        target = self.tmp / "real-evidence.txt"
        target.write_text(
            "\n".join(f"{k}: {v}" for k, v in self.evidence_fields().items()) + "\n",
            encoding="utf-8",
        )
        (self.staging / "release-evidence-v0.29.0.txt").symlink_to(target)
        self.with_tools()
        self.assertFalse(watcher.handle_apk(self.apk))

    def test_production_refuses_evidence_that_disagrees_with_the_artifact(self) -> None:
        self.provenance()
        self.with_tools()
        cases = [
            {"schema": "other-schema"},
            {"package": "com.jeffers.other"},
            {"versionName": "0.29.1"},
            {"versionCode": "2026121302"},
            {"apkSha256": "cd" * 32},
            {"signerSha256": OTHER_SIGNER},
            {"commit": "not-a-sha"},
            {"source": "local-tree"},
            {"reproducible": "unchecked"},
            {"runUrl": "https://example.test/actions/runs/1"},
            {"builtAt": "2026-12-14 18:00:00"},
        ]
        for overrides in cases:
            with self.subTest(overrides=overrides):
                self.write_evidence(**overrides)
                self.assertFalse(watcher.handle_apk(self.apk))
                self.assertFalse(self.repo.exists())

    def test_production_refuses_evidence_with_unknown_repeated_or_malformed_lines(self) -> None:
        self.provenance()
        self.with_tools()
        fields = self.evidence_fields()
        body = "\n".join(f"{k}: {v}" for k, v in fields.items())
        for name, text in {
            "unknown field": body + "\nnote: trust me\n",
            "repeated field": body + f"\ncommit: {'2' * 40}\n",
            "malformed line": body + "\nthis is not key value\n",
            "missing field": "\n".join(
                f"{k}: {v}" for k, v in fields.items() if k != "reproducible"
            )
            + "\n",
        }.items():
            with self.subTest(case=name):
                self.write_evidence(text=text)
                self.assertFalse(watcher.handle_apk(self.apk))
                self.assertFalse(self.repo.exists())

    def test_production_refuses_an_unpinned_package_without_the_flag(self) -> None:
        os.environ.pop("FDROID_PINNED_SIGNERS", None)
        self.provenance()
        self.write_evidence()
        self.with_tools()
        self.assertTrue(watcher.require_signer_pin())
        self.assertFalse(watcher.handle_apk(self.apk))

    def test_production_refuses_a_pin_naming_another_signer(self) -> None:
        os.environ["FDROID_PINNED_SIGNERS"] = f"com.jeffers.phonediary={OTHER_SIGNER}"
        self.provenance()
        self.write_evidence()
        self.with_tools()
        self.assertFalse(watcher.handle_apk(self.apk))

    def test_local_developer_trees_are_identified_in_production(self) -> None:
        self.assertTrue(watcher.local_watch_root_problem(Path("/home/alice/Projects/fdroid-repo-public")))
        self.assertTrue(watcher.local_watch_root_problem(Path("/home/alice/Projects/app/staging")))
        self.assertTrue(watcher.local_watch_root_problem(Path("/Users/alice/Projects/app")))
        self.assertTrue(
            watcher.local_watch_root_problem(
                Path("/home/alice/Projects/app/android/app/build/outputs/apk/release")
            )
        )
        self.assertIsNone(watcher.local_watch_root_problem(Path("/var/lib/fdroid-repo")))
        self.assertIsNone(watcher.local_watch_root_problem(self.staging))

    def test_production_startup_refuses_a_local_tree_watch_root(self) -> None:
        local_root = Path("/home/alice/Projects/fdroid-repo-public")
        with mock.patch.object(watcher, "FDROID_ROOT", local_root), mock.patch.object(
            watcher, "STAGING_DIR", local_root / "staging"
        ):
            self.assertIsNotNone(watcher.production_root_problem(local_root, local_root / "staging"))
            with self.assertRaises(SystemExit):
                watcher.main()

    def test_dev_mode_keeps_the_local_tree_usable(self) -> None:
        os.environ.pop("PD_ENV", None)
        self.assertIsNone(
            watcher.production_root_problem(
                Path("/home/alice/Projects/fdroid-repo-public"),
                Path("/home/alice/Projects/fdroid-repo-public/staging"),
            )
        )
        self.assertFalse(watcher.require_signer_pin())

    def test_production_startup_requires_pinned_signers(self) -> None:
        os.environ.pop("FDROID_PINNED_SIGNERS", None)
        with mock.patch.object(watcher, "FDROID_ROOT", self.tmp / "root"), mock.patch.object(
            watcher, "STAGING_DIR", self.tmp / "root" / "staging"
        ):
            with self.assertRaises(SystemExit):
                watcher.main()

    def test_production_artifact_outside_a_safe_staging_dir_is_refused_even_when_staged(self) -> None:
        # A runtime patch of STAGING_DIR must not bypass the lockout: the artifact's own
        # path is checked again before evidence is considered.
        dev_staging = self.tmp / "home" / "alice" / "Projects" / "staging"
        dev_staging.mkdir(parents=True)
        dev_apk = dev_staging / self.apk.name
        dev_apk.write_bytes(self.apk.read_bytes())
        self.provenance()
        with mock.patch.object(watcher, "STAGING_DIR", dev_staging):
            watcher.provenance_path(dev_apk).write_text(
                watcher.provenance_path(self.apk).read_text(encoding="utf-8"), encoding="utf-8"
            )
            self.write_evidence()
            (dev_staging / "release-evidence-v0.29.0.txt").write_text(
                (self.staging / "release-evidence-v0.29.0.txt").read_text(encoding="utf-8"),
                encoding="utf-8",
            )
            self.with_tools()
            self.assertFalse(watcher.handle_apk(dev_apk))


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


class GitHubReleaseIngestTest(unittest.TestCase):
    """The watcher checks GitHub releases and ingests signed release APKs into F-Droid."""

    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="pd-watcher-gh-"))
        self.staging = self.tmp / "staging"
        self.staging.mkdir()
        self.repo = self.tmp / "repo"
        self.repo.mkdir()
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

    def with_tools(self, **kwargs) -> None:
        bin_dir = stub_tools(self.tmp, **kwargs)
        os.environ["PATH"] = f"{bin_dir}{os.pathsep}{os.environ.get('PATH', '')}"

    def test_check_github_releases_skips_draft(self) -> None:
        release = {
            "tag_name": "v0.30.1",
            "draft": True,
            "assets": [{"name": "com.jeffers.phonediary_2026121612.apk", "browser_download_url": "http://example.com/a.apk"}],
        }
        with mock.patch.object(watcher, "fetch_github_releases", return_value=[release]):
            count = watcher.check_github_releases(["test/repo"])
            self.assertEqual(count, 0)

    def test_check_github_releases_skips_already_in_repo(self) -> None:
        apk_name = "com.jeffers.phonediary_2026121612.apk"
        (self.repo / apk_name).write_bytes(b"existing")
        release = {
            "tag_name": "v0.30.1",
            "draft": False,
            "assets": [{"name": apk_name, "browser_download_url": "http://example.com/a.apk"}],
        }
        with mock.patch.object(watcher, "fetch_github_releases", return_value=[release]):
            count = watcher.check_github_releases(["test/repo"])
            self.assertEqual(count, 0)

    def test_check_github_releases_ingests_valid_apk(self) -> None:
        self.with_tools()
        apk_name = "com.jeffers.phonediary_2026121301.apk"
        apk_bytes = b"sample-apk-content"
        expected_hash = watcher.hashlib.sha256(apk_bytes).hexdigest()

        def fake_download(repo, tag, asset, dest_dir):
            name = asset.get("name")
            p = dest_dir / name
            if name.endswith(".apk"):
                p.write_bytes(apk_bytes)
            elif name.endswith(".sha256"):
                p.write_text(f"{expected_hash}  {apk_name}\n")
            return p

        release = {
            "tag_name": "v0.30.1",
            "draft": False,
            "assets": [
                {"name": apk_name, "browser_download_url": "http://example.com/a.apk"},
                {"name": f"{apk_name}.sha256", "browser_download_url": "http://example.com/a.apk.sha256"},
            ],
        }
        with mock.patch.object(watcher, "fetch_github_releases", return_value=[release]), \
             mock.patch.object(watcher, "download_release_asset", side_effect=fake_download):
            count = watcher.check_github_releases(["test/repo"])
            self.assertEqual(count, 1)
            published = self.repo / apk_name
            self.assertTrue(published.is_file())
            self.assertEqual(published.read_bytes(), apk_bytes)

    def test_check_github_releases_refuses_checksum_mismatch(self) -> None:
        self.with_tools()
        apk_name = "com.jeffers.phonediary_2026121301.apk"
        apk_bytes = b"sample-apk-content"

        def fake_download(repo, tag, asset, dest_dir):
            name = asset.get("name")
            p = dest_dir / name
            if name.endswith(".apk"):
                p.write_bytes(apk_bytes)
            elif name.endswith(".sha256"):
                p.write_text(f"{'0' * 64}  {apk_name}\n")
            return p

        release = {
            "tag_name": "v0.30.1",
            "draft": False,
            "assets": [
                {"name": apk_name, "browser_download_url": "http://example.com/a.apk"},
                {"name": f"{apk_name}.sha256", "browser_download_url": "http://example.com/a.apk.sha256"},
            ],
        }
        with mock.patch.object(watcher, "fetch_github_releases", return_value=[release]), \
             mock.patch.object(watcher, "download_release_asset", side_effect=fake_download):
            count = watcher.check_github_releases(["test/repo"])
            self.assertEqual(count, 0)
            self.assertFalse((self.repo / apk_name).exists())

    def test_check_github_releases_writes_release_notes_for_existing_apk(self) -> None:
        self.with_tools()
        apk_name = "com.jeffers.phonediary_2026121301.apk"
        (self.repo / apk_name).write_bytes(b"existing-bytes")
        notes = "Feature A and Feature B"
        release = {
            "tag_name": "v0.30.1",
            "draft": False,
            "body": notes,
            "assets": [
                {"name": apk_name, "browser_download_url": "http://example.com/a.apk"},
            ],
        }
        with mock.patch.object(watcher, "fetch_github_releases", return_value=[release]), \
             mock.patch.object(watcher, "FDROID_ROOT", self.tmp), \
             mock.patch.object(watcher, "apk_version_name", return_value="0.30.1"):
            count = watcher.check_github_releases(["test/repo"])
            self.assertEqual(count, 1)
            target = self.tmp / "metadata" / "com.jeffers.phonediary" / "en-US" / "changelogs" / "2026121301.txt"
            self.assertTrue(target.is_file())
            self.assertEqual(target.read_text(encoding="utf-8"), notes + "\n")

    def test_existing_changelog_is_not_regenerated_on_each_poll(self) -> None:
        self.with_tools()
        apk_name = "com.jeffers.phonediary_2026121301.apk"
        (self.repo / apk_name).write_bytes(b"existing-bytes")
        target = self.tmp / "metadata" / "com.jeffers.phonediary" / "en-US" / "changelogs" / "2026121301.txt"
        target.parent.mkdir(parents=True)
        target.write_text("Existing friendly notes.\n", encoding="utf-8")
        notes = "- A long release body that would be summarized again"
        release = {
            "tag_name": "v0.30.1",
            "draft": False,
            "body": notes,
            "assets": [
                {"name": apk_name, "browser_download_url": "http://example.com/a.apk"},
            ],
        }
        with mock.patch.object(watcher, "fetch_github_releases", return_value=[release]), \
             mock.patch.object(watcher, "FDROID_ROOT", self.tmp), \
             mock.patch.object(watcher, "apk_version_name", return_value="0.30.1"), \
             mock.patch.object(watcher, "write_release_notes") as writer:
            count = watcher.check_github_releases(["test/repo"])
        self.assertEqual(count, 0)
        writer.assert_not_called()
        self.assertEqual(target.read_text(encoding="utf-8"), "Existing friendly notes.\n")

    def test_check_github_releases_writes_release_notes_on_new_ingest(self) -> None:
        self.with_tools()
        apk_name = "com.jeffers.phonediary_2026121301.apk"
        apk_bytes = b"sample-apk-content"
        expected_hash = watcher.hashlib.sha256(apk_bytes).hexdigest()
        notes = "New release features"

        def fake_download(repo, tag, asset, dest_dir):
            name = asset.get("name")
            p = dest_dir / name
            if name.endswith(".apk"):
                p.write_bytes(apk_bytes)
            elif name.endswith(".sha256"):
                p.write_text(f"{expected_hash}  {apk_name}\n")
            return p

        release = {
            "tag_name": "v0.30.1",
            "draft": False,
            "body": notes,
            "assets": [
                {"name": apk_name, "browser_download_url": "http://example.com/a.apk"},
                {"name": f"{apk_name}.sha256", "browser_download_url": "http://example.com/a.apk.sha256"},
            ],
        }
        with mock.patch.object(watcher, "fetch_github_releases", return_value=[release]), \
             mock.patch.object(watcher, "download_release_asset", side_effect=fake_download), \
             mock.patch.object(watcher, "FDROID_ROOT", self.tmp):
            count = watcher.check_github_releases(["test/repo"])
            self.assertEqual(count, 1)
            target = self.tmp / "metadata" / "com.jeffers.phonediary" / "en-US" / "changelogs" / "2026121301.txt"
            self.assertTrue(target.is_file())
            self.assertEqual(target.read_text(encoding="utf-8"), notes + "\n")


class ChangelogSummaryTest(unittest.TestCase):
    """F-Droid shows 500 characters of what's new; the file must say everything within that."""

    def test_short_notes_are_written_verbatim(self) -> None:
        self.assertEqual(watcher.changelog_text("Two fixes"), "Two fixes\n")

    def test_short_formatted_notes_are_summarized_instead_of_pasted(self) -> None:
        notes = "- Fixes sync\n- Adds full-screen previews"
        with mock.patch.object(
            watcher,
            "summarize_notes",
            return_value="Fixes sync and adds full-screen previews.",
        ) as summarizer:
            text = watcher.changelog_text(notes)
        summarizer.assert_called_once_with(notes.strip())
        self.assertEqual(text, "Fixes sync and adds full-screen previews.\n")

    def test_short_notes_naming_tests_version_or_portal_are_summarized(self) -> None:
        for notes in [
            "Phone Diary 0.39.0 adds tabs",
            "Adds tests for the sync worker",
            "Changes the Supabase portal reporting",
        ]:
            with self.subTest(notes=notes):
                with mock.patch.object(watcher, "summarize_notes", return_value="Adds tabs.") as summarizer:
                    text = watcher.changelog_text(notes)
                summarizer.assert_called_once_with(notes)
                self.assertEqual(text, "Adds tabs.\n")

    def test_plain_summary_rejects_a_leading_bullet(self) -> None:
        self.assertFalse(watcher.is_plain_summary("- The paired home is five pages"))
        self.assertTrue(watcher.is_plain_summary("The paired home is five pages"))

    def test_summary_source_removes_task_code_artifacts(self) -> None:
        notes = (
            "### File-system consent category and storage permissions (KB-FS-02, Android foundation)\n"
            "- Detail.\n\n"
            "### The Round-12 t_d653ff7a sweep has one gate of its own (R12-AN-04/05)\n"
        )
        source = watcher.user_facing_source(notes)
        self.assertIn("File-system consent category and storage permissions", source)
        self.assertIn("The Round-12 sweep has one gate of its own", source)
        self.assertNotIn("KB-", source)
        self.assertNotIn("R12-", source)
        self.assertNotIn("t_", source)
        self.assertNotIn("(, )", source)

    def test_long_notes_are_summarized_locally(self) -> None:
        long_notes = "- " + "A very long changelog entry. " * 40
        with mock.patch.object(watcher, "summarize_notes", return_value="The release fixes the guard and the preview.") as summarizer:
            text = watcher.changelog_text(long_notes)
        summarizer.assert_called_once()
        self.assertEqual(text, "The release fixes the guard and the preview.\n")

    def test_an_overlong_summary_is_shortened_by_sentences(self) -> None:
        summary = ("First sentence. Second sentence that pushes it over. ") * 12
        with mock.patch.object(watcher, "summarize_notes", return_value=summary):
            text = watcher.changelog_text("- a long entry\n" * 60)
        self.assertLessEqual(len(text), 500)

    def test_no_summarizer_still_yields_a_bounded_text(self) -> None:
        with mock.patch.object(watcher, "summarize_notes", return_value=None):
            text = watcher.changelog_text("x" * 2000)
        self.assertLessEqual(len(text), 500)

    def test_summary_source_keeps_only_user_facing_headings(self) -> None:
        notes = (
            "## Phone Diary 0.39.1\n\n"
            "### The F-Droid watcher's \"What's new\" is written for people, not developers\n"
            "- Watcher tests pass.\n\n"
            "### The paired home is five tabs, a scan is spent at once, and errors are one dialog (t_abc12345)\n"
            "- Implementation detail.\n\n"
            "### The re-pair cancel test raced its own coroutine, and the portal goldens were stale\n"
            "- Tests pass.\n\n"
            "### Errors are one dialog for a blocking failure and inline text for a field mistake\n"
        )
        source = watcher.user_facing_source(notes)
        self.assertIn("- The paired home is five tabs", source)
        self.assertIn("- Errors are one dialog", source)
        self.assertNotIn("watcher", source)
        self.assertNotIn("test", source.lower())
        self.assertNotIn("portal", source)
        self.assertNotIn("t_abc12345", source)

    def test_summary_source_keeps_user_facing_bullets_under_generic_headings(self) -> None:
        notes = (
            "## Phone Diary 0.5.6\n\n"
            "## Added\n- Optional wake delivery with fallback.\n\n"
            "## Verification\n- Tests pass on every device.\n\n"
            "## Fixed\n- A wake delivery now repairs itself.\n\n"
            "### Session recovery and refresh reliability\n"
            "- Internal implementation detail.\n"
        )
        source = watcher.user_facing_source(notes)
        self.assertIn("Optional wake delivery with fallback", source)
        self.assertIn("A wake delivery now repairs itself", source)
        self.assertNotIn("Tests pass", source)
        self.assertNotIn("Internal implementation detail", source)
        self.assertNotIn("## Added", source)

    def test_summarizer_retries_with_hermes_when_summary_mentions_tests_or_portal(self) -> None:
        class FakeResponse:
            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def read(self):
                return json.dumps({"response": "Adds tests and updates the portal."}).encode()

        with mock.patch.object(watcher.urllib.request, "urlopen", return_value=FakeResponse()), \
             mock.patch.object(watcher, "ask_hermes", return_value="Fixes diary startup bugs.") as hermes:
            answer = watcher.summarize_notes("release notes")
        self.assertEqual(answer, "Fixes diary startup bugs.")
        hermes.assert_called_once_with("release notes")

    def test_summarizer_retries_with_hermes_when_summary_uses_developer_terms(self) -> None:
        class FakeResponse:
            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def read(self):
                return json.dumps({"response": "Fixes the VPN signer and PRAGMA hook."}).encode()

        with mock.patch.object(watcher.urllib.request, "urlopen", return_value=FakeResponse()), \
             mock.patch.object(watcher, "ask_hermes", return_value="Fixes update security checks.") as hermes:
            answer = watcher.summarize_notes("release notes")
        self.assertEqual(answer, "Fixes update security checks.")
        hermes.assert_called_once_with("release notes")

    def test_the_summarizer_posts_to_ollama_and_reads_the_answer(self) -> None:
        seen = {}

        class FakeResponse:
            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def read(self):
                return json.dumps({"response": "  Short answer.  "}).encode()

        def fake_urlopen(request, timeout=None):
            seen["url"] = request.full_url
            seen["body"] = json.loads(request.data.decode())
            return FakeResponse()

        with mock.patch.object(watcher.urllib.request, "urlopen", side_effect=fake_urlopen):
            self.assertEqual(watcher.summarize_notes("long text", model="m1"), "Short answer.")
        self.assertTrue(seen["url"].endswith("/api/generate"))
        self.assertEqual(seen["body"]["model"], "m1")
        self.assertEqual(seen["body"]["options"], {"temperature": 0, "seed": 0})
        self.assertEqual(seen["body"]["prompt"], watcher.summary_prompt("long text"))

    def test_summary_rules_ask_for_concise_user_facing_prose_without_padding(self) -> None:
        prompt = watcher.summary_prompt("release notes")
        self.assertIn("store-listing 'What's new' paragraph", prompt)
        self.assertIn("people who use this Android app, not for developers", prompt)
        self.assertIn("Use present tense and plain, friendly everyday English", prompt)
        self.assertIn("Keep only concrete changes a user directly sees or experiences in the Android app", prompt)
        self.assertIn("Omit tests, test coverage, verification, CI, build tooling, documentation, refactors", prompt)
        self.assertIn("Supabase backend changes, and parent portal changes", prompt)
        self.assertIn("Use only facts in the changelog; never invent, embellish, or generalize", prompt)
        self.assertIn("reply with exactly: NONE", prompt)
        self.assertIn("Avoid developer terms such as PRAGMA, SQLite, hook, signer, VPN", prompt)
        self.assertNotIn("Say update downloads for cache or redirect behaviour", prompt)
        self.assertNotIn("Aim for 400-490 characters", prompt)
        self.assertIn("Write 1 to 3 concise sentences covering only the facts below", prompt)
        self.assertIn("Never pad with vague claims", prompt)
        self.assertIn("Start directly with a verb such as Fixes, Adds, Resolves, Stops, or Improves", prompt)
        self.assertIn("Do not write a heading, intro, or filler", prompt)
        self.assertIn("No markdown, bullets, numbered lists, version numbers, release tags, repository names", prompt)
        self.assertTrue(prompt.endswith("\n\nrelease notes"))

    def test_summary_normalizer_removes_headings_versions_and_bullets(self) -> None:
        raw = (
            "### **Phone Diary 0.39.0**\n"
            "- - **Fixes** sync; - Adds full-screen previews.\n"
        )
        self.assertEqual(
            watcher.normalize_summary(raw),
            "Fixes sync; Adds full-screen previews.",
        )

    def test_summary_normalizer_removes_filler_lead_ins(self) -> None:
        for raw, expected in [
            (
                "Addresses several end-user facing changes: Policy validation on Samsung handsets is no longer refused.",
                "Policy validation on Samsung handsets is no longer refused.",
            ),
            (
                "### Key User-Visible Changes in Phone Diary 0.35.1: - Adds full-screen previews.",
                "Adds full-screen previews.",
            ),
            (
                "This release includes several improvements: Fixes sync and improves downloads.",
                "Fixes sync and improves downloads.",
            ),
        ]:
            with self.subTest(raw=raw):
                self.assertEqual(watcher.normalize_summary(raw), expected)

    def test_hermes_fallback_uses_the_same_summary_rules(self) -> None:
        seen = {}

        class Completed:
            returncode = 0
            stdout = "### Phone Diary 0.39.0 - **Fixes** sync.\n"
            stderr = ""

        def fake_run(command, **kwargs):
            seen["command"] = command
            return Completed()

        with mock.patch.object(watcher.shutil, "which", return_value="/usr/bin/hermes"), \
             mock.patch.object(watcher.subprocess, "run", side_effect=fake_run):
            answer = watcher.ask_hermes("release notes")
        self.assertEqual(answer, "Fixes sync.")
        self.assertEqual(seen["command"], ["/usr/bin/hermes", "-z", watcher.summary_prompt("release notes")])

    def test_a_dead_summarizer_falls_through_to_hermes_then_gives_up(self) -> None:
        # The local model is preferred, but a dead one must not be the end: the
        # one-shot Hermes call is tried, and only when both fail does it return None.
        with mock.patch.object(watcher.urllib.request, "urlopen", side_effect=OSError("refused")), \
             mock.patch.object(watcher, "ask_hermes", return_value=None) as hermes:
            self.assertIsNone(watcher.summarize_notes("text"))
        hermes.assert_called_once_with("text")

    def test_the_hermes_answer_is_used_when_the_local_model_is_dead(self) -> None:
        with mock.patch.object(watcher.urllib.request, "urlopen", side_effect=OSError("refused")), \
             mock.patch.object(watcher, "ask_hermes", return_value="Hermes said this."):
            self.assertEqual(watcher.summarize_notes("text"), "Hermes said this.")

    def test_summary_source_returns_empty_when_all_sections_are_internal_or_portal(self) -> None:
        for notes in [
            "## [0.45.0] — 2026-12-24\n",
            "## [0.42.0] — 2026-12-24\n### The portal prints dark themes as one ink\n- portal/test/a11y.test.mjs\n",
            "## [0.40.0] — 2026-12-23\n### The release workflow pinned versionCode's date\n- signed-release.yml\n",
        ]:
            with self.subTest(notes=notes):
                self.assertEqual(watcher.user_facing_source(notes), "")

    def test_summary_source_filters_portal_only_sections_by_body(self) -> None:
        notes = (
            "## [0.41.0] — 2026-12-24\n"
            "### The snapshot modal's accessibility is a gate, not a manual check\n"
            "- `portal/test/a11y/snapshot-modal.test.mjs` runs axe-core in real Chromium.\n\n"
            "### The snapshot preview can be fetched as a fragment\n"
            "- `?fragment=1` returns SSR SVG markup with no script.\n\n"
            "### The child can inspect the latest structural screen schematic on their own phone (t_8b801cd3)\n"
            "- `AppGuardService` writes a sanitized copy for `ScreenPreviewCanvas` with TalkBack support.\n"
        )
        source = watcher.user_facing_source(notes)
        self.assertIn("The child can inspect the latest structural screen schematic on their own phone", source)
        self.assertNotIn("snapshot modal", source.lower())
        self.assertNotIn("fragment", source.lower())

    def test_summarize_notes_uses_maintenance_summary_without_calling_models_when_filtered_empty(self) -> None:
        notes = "## [0.42.0] — 2026-12-24\n### The portal prints dark themes as one ink\n- portal/test/print.test.mjs\n"
        with mock.patch.object(watcher.urllib.request, "urlopen") as urlopen, \
             mock.patch.object(watcher, "ask_hermes") as hermes:
            answer = watcher.summarize_notes(notes)
        self.assertEqual(answer, watcher.MAINTENANCE_SUMMARY)
        urlopen.assert_not_called()
        hermes.assert_not_called()

    def test_ollama_meta_refusal_or_none_maps_to_maintenance_summary(self) -> None:
        refusals = [
            "NONE",
            'There are no user-facing changes in the provided text—it only describes how the release was built.',
            "Nothing in this entry changes the Android app for users; it only adjusts the print styles.",
            "Nothing here is something a person using the app would see or notice.",
        ]
        for refusal in refusals:
            with self.subTest(refusal=refusal):
                class FakeResponse:
                    def __enter__(self):
                        return self
                    def __exit__(self, *args):
                        return False
                    def read(self):
                        return json.dumps({"response": refusal}).encode()

                with mock.patch.object(watcher.urllib.request, "urlopen", return_value=FakeResponse()), \
                     mock.patch.object(watcher, "ask_hermes") as hermes:
                    answer = watcher.summarize_notes("plain internal text")
                self.assertEqual(answer, watcher.MAINTENANCE_SUMMARY)
                hermes.assert_not_called()

    def test_hermes_meta_refusal_maps_to_maintenance_summary(self) -> None:
        class Completed:
            returncode = 0
            stdout = "Nothing in this entry changes the Android app for users."
            stderr = ""

        with mock.patch.object(watcher.shutil, "which", return_value="/usr/bin/hermes"), \
             mock.patch.object(watcher.subprocess, "run", return_value=Completed()):
            self.assertEqual(watcher.ask_hermes("notes"), watcher.MAINTENANCE_SUMMARY)

    def test_hermes_internal_wording_is_rejected(self) -> None:
        class Completed:
            returncode = 0
            stdout = "Fixes the VPN signer and Supabase portal tests."
            stderr = ""

        with mock.patch.object(watcher.shutil, "which", return_value="/usr/bin/hermes"), \
             mock.patch.object(watcher.subprocess, "run", return_value=Completed()):
            self.assertIsNone(watcher.ask_hermes("notes"))

    def test_maintenance_summary_translates_to_spanish_deterministically(self) -> None:
        with mock.patch.object(watcher.urllib.request, "urlopen") as urlopen, \
             mock.patch.object(watcher.shutil, "which") as which:
            es = watcher.localized_changelog_text(watcher.MAINTENANCE_SUMMARY + "\n", locale="es-ES")
        self.assertEqual(es, watcher.MAINTENANCE_SUMMARY_ES + "\n")
        self.assertLessEqual(len(es), 500)
        urlopen.assert_not_called()
        which.assert_not_called()

    def test_translate_summary_posts_to_ollama_and_bounds_length(self) -> None:
        seen = {}

        class FakeResponse:
            def __enter__(self):
                return self
            def __exit__(self, *args):
                return False
            def read(self):
                return json.dumps({"response": "Corrige el inicio de sesión y mejora el diario."}).encode()

        def fake_urlopen(request, timeout=None):
            seen["body"] = json.loads(request.data.decode())
            return FakeResponse()

        with mock.patch.object(watcher.urllib.request, "urlopen", side_effect=fake_urlopen):
            es = watcher.localized_changelog_text("Fixes login and improves the diary.\n", locale="es-ES")
        self.assertEqual(es, "Corrige el inicio de sesión y mejora el diario.\n")
        self.assertIn("Spanish", seen["body"]["prompt"])
        self.assertTrue(seen["body"]["prompt"].endswith("\n\nFixes login and improves the diary."))

    def test_translate_summary_falls_back_to_hermes_when_ollama_fails(self) -> None:
        class Completed:
            returncode = 0
            stdout = "Añade un botón Cancelar al volver a vincular.\n"
            stderr = ""

        with mock.patch.object(watcher.urllib.request, "urlopen", side_effect=OSError("refused")), \
             mock.patch.object(watcher.shutil, "which", return_value="/usr/bin/hermes"), \
             mock.patch.object(watcher.subprocess, "run", return_value=Completed()):
            es = watcher.translate_summary("Adds a Cancel button during re-pairing.", locale="es-ES")
        self.assertEqual(es, "Añade un botón Cancelar al volver a vincular.")

    def test_write_release_notes_writes_both_en_and_es_files(self) -> None:
        with tempfile.TemporaryDirectory(prefix="pd-watcher-i18n-") as tmp:
            root = Path(tmp)
            with mock.patch.object(watcher, "FDROID_ROOT", root), \
                 mock.patch.object(watcher, "CHANGELOG_LOCALES", ("en-US", "es-ES")), \
                 mock.patch.object(watcher, "translate_summary", return_value="Corrige el error de sincronización."):
                changed = watcher.write_release_notes(
                    "com.jeffers.phonediary", "0.46.0", 2026122501, "Fixes sync error."
                )
            self.assertTrue(changed)
            en_file = root / "metadata/com.jeffers.phonediary/en-US/changelogs/2026122501.txt"
            es_file = root / "metadata/com.jeffers.phonediary/es-ES/changelogs/2026122501.txt"
            self.assertEqual(en_file.read_text(encoding="utf-8"), "Fixes sync error.\n")
            self.assertEqual(es_file.read_text(encoding="utf-8"), "Corrige el error de sincronización.\n")


if __name__ == "__main__":
    unittest.main()
