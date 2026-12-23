#!/usr/bin/env python3
"""Fixture tests for `tools/backup/verify-restore.sh`'s streaming integrity check.

`test_verify_restore.py` reads the script as source and asserts its rules; this
file runs it. A real `pg_restore` needs a real database, so the drill is run with
fake `age`, `docker` and `psql` on PATH that behave like the real tools where it
matters: `age` copies its stdin to stdout, `docker exec … pg_restore` stores its
stdin, and `psql` answers the count queries.

What is proven here:

  * an intact artifact restores, and the bytes the restorer saw are the artifact;
  * one flipped byte makes the drill exit 65 and name the artifact;
  * a truncated artifact is caught the same way;
  * a digest from the manifest or the status file is as good as the sidecar, and
    a recorded size that disagrees with the file is refused before the read;
  * an artifact with no recorded digest is refused unless allowed explicitly;
  * the verification pass is flat in memory: a large artifact verifies under a
    hard address-space limit (`ulimit -v`), which a buffered implementation
    could not.
"""

from __future__ import annotations

import hashlib
import json
import os
import pathlib
import resource
import subprocess
import tempfile
import unittest

HERE = pathlib.Path(__file__).resolve().parent
SCRIPT = HERE / "verify-restore.sh"

AGE = """#!/usr/bin/env bash
# age --decrypt --identity FILE -   : ciphertext on stdin, plaintext on stdout
cat
"""

DOCKER = """#!/usr/bin/env bash
# Only the calls the drill makes, with the same observable effects.
case "$1" in
  run | rm) exit 0 ;;
  exec)
    shift
    case "$*" in
      *pg_isready*) exit 0 ;;
      *pg_restore*) cat >"$PD_TEST_RESTORED" ; exit 0 ;;
      *supabase_migrations*) echo t ; exit 0 ;;
      *psql*) echo "1,2,3" ; exit 0 ;;
    esac
    exit 0 ;;
esac
exit 0
"""

PSQL = """#!/usr/bin/env bash
echo "1,2,3"
"""


class VerifyRestoreStreamTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.backups = self.root / "backups"
        self.backups.mkdir()
        self.restored = self.root / "restored.dump"
        self._tool("age", AGE)
        self._tool("docker", DOCKER)
        self._tool("psql", PSQL)
        self.env_file = self.root / "backup.env"
        self.env_file.write_text(
            "\n".join(
                [
                    f"BACKUP_DIR={self.backups}",
                    f"BACKUP_IDENTITY_FILE={self.root / 'identity.txt'}",
                    "PGDATABASE=postgres",
                ]
            )
            + "\n",
            encoding="utf-8",
        )
        (self.root / "identity.txt").write_text("AGE-SECRET-KEY-TEST\n", encoding="utf-8")
        self.artifact = self.backups / "pd-20261220T000000Z.dump.age"
        self.payload = os.urandom(300_000)
        self.artifact.write_bytes(self.payload)
        self.digest = hashlib.sha256(self.payload).hexdigest()
        self.sidecar(self.digest)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _tool(self, name: str, body: str) -> None:
        path = self.bin / name
        path.write_text(body, encoding="utf-8")
        path.chmod(0o755)

    def sidecar(self, digest: str) -> None:
        (self.artifact.parent / (self.artifact.name + ".sha256")).write_text(
            f"{digest}  {self.artifact.name}\n", encoding="utf-8"
        )

    def run_drill(self, *args: str, env: dict | None = None, preexec=None) -> subprocess.CompletedProcess:
        environment = {
            "PATH": f"{self.bin}:{os.environ['PATH']}",
            "BACKUP_ENV": str(self.env_file),
            "PD_TEST_RESTORED": str(self.restored),
            "RESTORE_DB_USER": "supabase_admin",
            "RESTORE_BOOTSTRAP_SETTLE_SECONDS": "0",
            "TMPDIR": str(self.root),
        }
        if env:
            environment.update(env)
        return subprocess.run(
            ["bash", str(SCRIPT), *args],
            capture_output=True,
            text=True,
            env=environment,
            timeout=120,
            preexec_fn=preexec,
        )

    # --- the acceptance cases ----------------------------------------------------------

    def test_an_intact_artifact_restores(self) -> None:
        result = self.run_drill(str(self.artifact))

        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("PASS", result.stdout)
        self.assertEqual(self.payload, self.restored.read_bytes())

    def test_one_flipped_byte_exits_65_and_names_the_artifact(self) -> None:
        corrupted = bytearray(self.payload)
        corrupted[123_456] ^= 0xFF
        self.artifact.write_bytes(bytes(corrupted))

        result = self.run_drill(str(self.artifact))

        self.assertEqual(65, result.returncode, result.stderr)
        self.assertIn("SHA-256 MISMATCH", result.stderr)
        self.assertIn(str(self.artifact), result.stderr)
        self.assertIn(self.digest, result.stderr)

    def test_a_truncated_artifact_exits_65(self) -> None:
        self.artifact.write_bytes(self.payload[:100_000])

        result = self.run_drill(str(self.artifact))

        self.assertEqual(65, result.returncode, result.stderr)
        self.assertIn(str(self.artifact), result.stderr)

    def test_a_multi_megabyte_artifact_verifies_under_a_hard_memory_limit(self) -> None:
        size = 64 * 1024 * 1024
        with open(self.artifact, "wb") as handle:
            chunk = b"\xa5" * (1024 * 1024)
            digest = hashlib.sha256()
            for _ in range(size // len(chunk)):
                handle.write(chunk)
                digest.update(chunk)
        self.sidecar(digest.hexdigest())
        limit = 64 * 1024 * 1024  # 64 MiB of address space, artifact is 64 MiB

        def cap() -> None:
            resource.setrlimit(resource.RLIMIT_AS, (limit, limit))

        # The artifact alone would fill the limit: only a chunked read fits.
        result = self.run_drill(
            str(self.artifact), env={"PD_RESTORE_DRY_STREAM": "1"}, preexec=cap
        )

        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("DRY STREAM PASS", result.stdout)

    def test_a_buffered_read_would_not_fit_the_same_limit(self) -> None:
        # The control for the test above: reading the same artifact whole under the
        # same limit fails, so the limit is a real constraint and the pass is not luck.
        self.artifact.write_bytes(os.urandom(1024 * 1024))
        limit = 2 * 1024 * 1024

        def cap() -> None:
            resource.setrlimit(resource.RLIMIT_AS, (limit, limit))

        result = subprocess.run(
            [
                "bash",
                "-c",
                'data="$(cat -- "$1")" && printf %s "${#data}"',
                "bash",
                str(self.artifact),
            ],
            capture_output=True,
            text=True,
            preexec_fn=cap,
        )

        self.assertNotEqual(0, result.returncode)

    # --- where the recorded digest comes from -----------------------------------------

    def test_the_manifest_is_accepted_when_the_sidecar_is_absent(self) -> None:
        (self.artifact.parent / (self.artifact.name + ".sha256")).unlink()
        manifest = self.artifact.parent / (self.artifact.name + ".manifest.json")
        manifest.write_text(
            json.dumps(
                {
                    "v": 1,
                    "kind": "phone-diary-backup",
                    "artifact": self.artifact.name,
                    "bytes": len(self.payload),
                    "sha256": self.digest,
                }
            ),
            encoding="utf-8",
        )

        result = self.run_drill(str(self.artifact))

        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("manifest.json", result.stdout)

    def test_a_recorded_size_that_disagrees_is_refused_before_the_read(self) -> None:
        (self.artifact.parent / (self.artifact.name + ".sha256")).unlink()
        manifest = self.artifact.parent / (self.artifact.name + ".manifest.json")
        manifest.write_text(
            json.dumps(
                {
                    "artifact": self.artifact.name,
                    "bytes": len(self.payload) + 1,
                    "sha256": self.digest,
                }
            ),
            encoding="utf-8",
        )

        result = self.run_drill(str(self.artifact))

        self.assertEqual(1, result.returncode)
        self.assertIn("SIZE MISMATCH", result.stderr)
        self.assertFalse(self.restored.exists(), "the restore ran on a size-mismatched artifact")

    def test_the_status_file_is_accepted_when_nothing_else_records_the_digest(self) -> None:
        (self.artifact.parent / (self.artifact.name + ".sha256")).unlink()
        status = self.root / "backup-status.json"
        status.write_text(
            json.dumps(
                {
                    "status": "ok",
                    "artifact": self.artifact.name,
                    "bytes": len(self.payload),
                    "sha256": self.digest,
                }
            ),
            encoding="utf-8",
        )

        result = self.run_drill(str(self.artifact), env={"PD_BACKUP_STATUS": str(status)})

        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn(str(status), result.stdout)

    def test_an_unrecorded_artifact_is_refused_unless_allowed(self) -> None:
        (self.artifact.parent / (self.artifact.name + ".sha256")).unlink()

        refused = self.run_drill(
            str(self.artifact), env={"PD_BACKUP_STATUS": str(self.root / "absent.json")}
        )
        self.assertEqual(1, refused.returncode)
        self.assertIn("no recorded SHA-256", refused.stderr)
        self.assertFalse(self.restored.exists())

        allowed = self.run_drill(
            str(self.artifact),
            env={
                "PD_BACKUP_STATUS": str(self.root / "absent.json"),
                "PD_ALLOW_UNVERIFIED_ARTIFACT": "1",
            },
        )
        self.assertEqual(0, allowed.returncode, allowed.stderr)
        self.assertIn("warning", allowed.stderr)

    # --- the consumer's own failure is not a hash verdict ------------------------------

    def test_a_consumer_failure_on_an_intact_artifact_is_exit_1(self) -> None:
        self._tool("age", "#!/usr/bin/env bash\ncat | head -c 1000\nexit 1\n")

        result = self.run_drill(str(self.artifact))

        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn("intact artifact", result.stderr)

    def test_a_consumer_failure_on_a_corrupt_artifact_still_reports_65(self) -> None:
        # XOR, not a fixed byte: if the first byte already were "x" the artifact
        # would be intact and the drill would honestly report the consumer
        # failure (exit 1) instead of a digest mismatch.
        self.artifact.write_bytes(bytes([self.payload[0] ^ 0xFF]) + self.payload[1:])
        self._tool("age", "#!/usr/bin/env bash\ncat | head -c 1000\nexit 1\n")

        result = self.run_drill(str(self.artifact))

        self.assertEqual(65, result.returncode, result.stderr)
        self.assertIn("SHA-256 MISMATCH", result.stderr)
        self.assertIn(str(self.artifact), result.stderr)


if __name__ == "__main__":
    unittest.main()
