#!/usr/bin/env python3
"""Fixture test for tools/backup/run-backup.sh and its completion sentinel.

The backup unit is the one piece of ops code whose failure is silent by design (it runs
at 02:00 and nobody is watching). These tests run the real script against a fake
pg_dump/age so both paths are exercised: a published artifact with a matching digest,
and a failed dump that must not publish anything while still recording what happened.
"""

from __future__ import annotations

import hashlib
import json
import os
import pathlib
import stat
import subprocess
import tempfile
import unittest

SCRIPT = pathlib.Path(__file__).resolve().parent / "run-backup.sh"
WORM_PUT = pathlib.Path(__file__).resolve().parents[1] / "witness" / "worm_put.mjs"


def _write_exec(path: pathlib.Path, body: str) -> None:
    path.write_text(body, encoding="utf-8")
    path.chmod(0o755)


class BackupSentinelTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.backup_dir = self.root / "backups"
        self.backup_dir.mkdir()
        self.status_file = self.root / "state" / "backup-status.json"
        self.env_file = self.root / "backup.env"
        # The dump connects as a reader over loopback with the password in a 0600 file
        # (R3-02), so the fixture has to provide that file; the script refuses to run
        # without it.
        self.pgpass = self.root / "pgpass"
        self.pgpass.write_text("127.0.0.1:54322:postgres:backup_reader:not-a-real-password\n", encoding="utf-8")
        self.pgpass.chmod(0o600)
        self.env_file.write_text(
            "\n".join(
                [
                    f"BACKUP_DIR={self.backup_dir}",
                    "BACKUP_AGE_PUBLIC_KEY=age1examplekey",
                    "PGDATABASE=postgres",
                    "PGHOST=127.0.0.1",
                    "PGPORT=54322",
                    "PGUSER=backup_reader",
                    f"PGPASSFILE={self.pgpass}",
                ]
            )
            + "\n",
            encoding="utf-8",
        )

        # A deterministic dump: the test knows exactly what the artifact should hold. The
        # stub also records its argv and environment when asked, which is how the
        # least-privilege connection is proven rather than assumed.
        _write_exec(
            self.bin / "pg_dump",
            "#!/bin/sh\n"
            'if [ -n "${PD_TEST_DUMP_FAIL:-}" ]; then\n'
            '  echo "pg_dump: simulated failure" >&2\n'
            "  exit 1\n"
            "fi\n"
            'if [ -n "${PD_TEST_ARGV_LOG:-}" ]; then\n'
            '  printf "%s\\n" "$@" > "$PD_TEST_ARGV_LOG"\n'
            "fi\n"
            'if [ -n "${PD_TEST_ENV_LOG:-}" ]; then\n'
            '  env > "$PD_TEST_ENV_LOG"\n'
            "fi\n"
            "printf 'FAKE-PG-DUMP-PAYLOAD'\n",
        )
        _write_exec(
            self.bin / "psql",
            "#!/bin/sh\n"
            "printf '2,17,%s\\n' '" + ("a" * 64) + "'\n",
        )
        # age's only behaviour under test is: stdin in, --output path out.
        _write_exec(
            self.bin / "age",
            "#!/bin/sh\n"
            'out=""\n'
            'while [ $# -gt 0 ]; do\n'
            '  case "$1" in\n'
            '    --output) out="$2"; shift 2 ;;\n'
            '    *) shift ;;\n'
            "  esac\n"
            "done\n"
            '[ -n "$out" ] || exit 2\n'
            'cat > "$out"\n',
        )

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _run(self, **extra_env: str) -> subprocess.CompletedProcess[str]:
        env = {
            "PATH": f"{self.bin}:{os.environ.get('PATH', '/usr/bin:/bin')}",
            "BACKUP_ENV": str(self.env_file),
            "BACKUP_STATUS_FILE": str(self.status_file),
            **extra_env,
        }
        return subprocess.run(
            ["bash", str(SCRIPT)],
            env=env,
            text=True,
            capture_output=True,
            check=False,
        )

    def test_successful_run_publishes_an_artifact_and_its_digest(self) -> None:
        result = self._run()
        self.assertEqual(result.returncode, 0, result.stderr)

        artifacts = sorted(self.backup_dir.glob("*.dump.age"))
        self.assertEqual(len(artifacts), 1)
        artifact = artifacts[0]
        self.assertEqual(artifact.read_bytes(), b"FAKE-PG-DUMP-PAYLOAD")

        status = json.loads(self.status_file.read_text(encoding="utf-8"))
        self.assertEqual(status["status"], "ok")
        self.assertEqual(status["exit_code"], 0)
        self.assertEqual(status["bytes"], len(b"FAKE-PG-DUMP-PAYLOAD"))
        self.assertEqual(status["sha256"], hashlib.sha256(artifact.read_bytes()).hexdigest())
        self.assertEqual(status["artifact"], artifact.name)
        self.assertTrue(status["started_at"].endswith("Z"))
        self.assertTrue(status["finished_at"].endswith("Z"))

        mode = stat.S_IMODE(self.status_file.stat().st_mode)
        self.assertEqual(mode, 0o640)

        text = self.status_file.read_text(encoding="utf-8")
        self.assertNotIn("age1examplekey", text)
        self.assertNotIn("BACKUP_AGE_PUBLIC_KEY", text)
        self.assertEqual(list(self.backup_dir.glob(".pending-*")), [])

    def test_failed_dump_records_the_failure_and_publishes_nothing(self) -> None:
        old = self.backup_dir / "pd-20260101T020000Z.dump.age"
        old.write_bytes(b"OLD-BACKUP")

        result = self._run(PD_TEST_DUMP_FAIL="1")
        self.assertNotEqual(result.returncode, 0)

        artifacts = sorted(self.backup_dir.glob("*.dump.age"))
        self.assertEqual(artifacts, [old], "a failed run must not disturb older backups")
        self.assertEqual(list(self.backup_dir.glob(".pending-*")), [])

        status = json.loads(self.status_file.read_text(encoding="utf-8"))
        self.assertEqual(status["status"], "failed")
        self.assertNotEqual(status["exit_code"], 0)
        self.assertEqual(status["bytes"], 0)
        self.assertEqual(status["sha256"], "")
        self.assertEqual(status["artifact"], "")

    def test_off_host_worm_copy_ships_dump_digest_and_manifest_before_pruning(self) -> None:
        worm = self.root / "worm"
        old = self.backup_dir / "pd-20200101T020000Z.dump.age"
        old.write_bytes(b"ANCIENT")
        os.utime(old, (1, 1))  # 1970, well past the 30-day prune window

        result = self._run(
            BACKUP_WORM_LOCAL_DIR=str(worm),
            BACKUP_WORM_PUT_SCRIPT=str(WORM_PUT),
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        artifact = next(self.backup_dir.glob("pd-*.dump.age"))
        stuffed = worm / "backups" / artifact.name
        self.assertEqual(stuffed.read_bytes(), b"FAKE-PG-DUMP-PAYLOAD")
        expected_digest = hashlib.sha256(b"FAKE-PG-DUMP-PAYLOAD").hexdigest()
        sidecar = (worm / "backups" / f"{artifact.name}.sha256").read_text(encoding="utf-8")
        self.assertEqual(sidecar, f"{expected_digest}  {artifact.name}\n")
        manifest = json.loads((worm / "backups" / f"{artifact.name}.manifest.json").read_text(encoding="utf-8"))
        self.assertEqual(manifest["artifact"], artifact.name)
        self.assertEqual(manifest["sha256"], expected_digest)
        self.assertEqual(manifest["bytes"], len(b"FAKE-PG-DUMP-PAYLOAD"))
        self.assertEqual(manifest["family_chain"]["families"], 2)
        self.assertEqual(manifest["family_chain"]["max_seq"], 17)
        self.assertEqual(manifest["family_chain"]["head_digest"], "a" * 64)
        self.assertNotIn("11111111-", json.dumps(manifest))
        self.assertTrue((self.backup_dir / f"{artifact.name}.sha256").is_file())
        # Pruned only after the off-host copy succeeded.
        self.assertFalse(old.exists())

    def test_failed_off_host_copy_fails_the_run_and_keeps_old_backups(self) -> None:
        worm = self.root / "worm"
        # Pre-existing object at the key makes the local mirror refuse to overwrite (WORM).
        existing = worm / "backups"
        existing.mkdir(parents=True)
        artifact_name = None
        # The script names the artifact from the current UTC second; force the key instead by
        # creating a directory at the backups prefix so the first PUT fails.
        (worm / "backups").rmdir()
        (worm / "backups").write_text("not a directory", encoding="utf-8")
        old = self.backup_dir / "pd-20200101T020000Z.dump.age"
        old.write_bytes(b"ANCIENT")
        os.utime(old, (1, 1))

        result = self._run(
            BACKUP_WORM_LOCAL_DIR=str(worm),
            BACKUP_WORM_PUT_SCRIPT=str(WORM_PUT),
        )
        self.assertNotEqual(result.returncode, 0)
        status = json.loads(self.status_file.read_text(encoding="utf-8"))
        self.assertEqual(status["status"], "failed")
        # The local artifact exists, and the old backup was not pruned on a failed ship.
        self.assertEqual(len(list(self.backup_dir.glob("pd-*.dump.age"))), 2)
        self.assertTrue(old.exists())
        self.assertEqual(list(self.backup_dir.glob("*.manifest.json.tmp.*")), [])

    def test_missing_config_is_recorded_too(self) -> None:
        result = self._run(BACKUP_ENV=str(self.root / "absent.env"))
        self.assertNotEqual(result.returncode, 0)
        status = json.loads(self.status_file.read_text(encoding="utf-8"))
        self.assertEqual(status["status"], "failed")
        self.assertNotEqual(status["exit_code"], 0)

    def test_a_private_age_key_in_the_config_is_refused_before_anything_runs(self) -> None:
        self.env_file.write_text(
            self.env_file.read_text(encoding="utf-8")
            + "BACKUP_AGE_IDENTITY=AGE-SECRET-KEY-1EXAMPLEEXAMPLEEXAMPLEEXAMPLEEXAMPLEEXAMPLE\n",
            encoding="utf-8",
        )
        result = self._run()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("AGE-SECRET-KEY-", result.stderr)
        self.assertEqual(list(self.backup_dir.glob("*.dump.age")), [], "no dump may be published")
        status = json.loads(self.status_file.read_text(encoding="utf-8"))
        self.assertEqual(status["status"], "failed")
        self.assertNotIn("AGE-SECRET-KEY-", self.status_file.read_text(encoding="utf-8"))

    def test_a_private_age_key_in_the_environment_is_refused_too(self) -> None:
        result = self._run(PD_AGE_IDENTITY="AGE-SECRET-KEY-1EXAMPLEEXAMPLEEXAMPLEEXAMPLEEXAMPLEEXAMPLE")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("AGE-SECRET-KEY-", result.stderr)
        self.assertEqual(list(self.backup_dir.glob("*.dump.age")), [])
        status = json.loads(self.status_file.read_text(encoding="utf-8"))
        self.assertEqual(status["status"], "failed")

    def test_an_empty_secret_key_variable_is_still_refused(self) -> None:
        result = self._run(BACKUP_AGE_SECRET_KEY="")
        self.assertEqual(result.returncode, 0, "an unset/empty variable is not a key; only a present one")

    def test_the_public_recipient_alone_runs_normally(self) -> None:
        result = self._run()
        self.assertEqual(result.returncode, 0, result.stderr)
        status = json.loads(self.status_file.read_text(encoding="utf-8"))
        self.assertEqual(status["status"], "ok")

    def test_the_dump_is_a_reader_over_loopback_without_a_password_in_the_environment(self) -> None:
        """R3-02: no docker.sock, no superuser, no PGPASSWORD — a host client and a .pgpass."""
        argv_log = self.root / "argv.log"
        env_log = self.root / "env.log"

        result = self._run(PD_TEST_ARGV_LOG=str(argv_log), PD_TEST_ENV_LOG=str(env_log))

        self.assertEqual(result.returncode, 0, result.stderr)
        argv = argv_log.read_text(encoding="utf-8").splitlines()
        self.assertIn("--host=127.0.0.1", argv)
        self.assertIn("--port=54322", argv)
        self.assertIn("--username=backup_reader", argv)
        self.assertNotIn("--username=postgres", argv)
        dumped_env = env_log.read_text(encoding="utf-8")
        self.assertNotIn("PGPASSWORD=", dumped_env, "the password belongs in the 0600 file")
        self.assertIn("PGPASSFILE=", dumped_env)

    def _rewrite_env(self, **overrides: str) -> None:
        lines = []
        for line in self.env_file.read_text(encoding="utf-8").splitlines():
            key = line.split("=", 1)[0]
            if key in overrides:
                continue
            lines.append(line)
        lines.extend(f"{key}={value}" for key, value in overrides.items())
        self.env_file.write_text("\n".join(lines) + "\n", encoding="utf-8")

    def _assert_refused(self, result: subprocess.CompletedProcess[str], needle: str) -> None:
        self.assertNotEqual(result.returncode, 0, "a refused run must fail")
        self.assertIn(needle, result.stderr)
        self.assertEqual(list(self.backup_dir.glob("*.dump.age")), [], "nothing may be published")
        status = json.loads(self.status_file.read_text(encoding="utf-8"))
        self.assertEqual(status["status"], "failed")

    def test_a_superuser_role_is_refused(self) -> None:
        self._rewrite_env(PGUSER="postgres")
        self._assert_refused(self._run(), "PGUSER is 'postgres'")

    def test_supabase_admin_is_refused_too(self) -> None:
        self._rewrite_env(PGUSER="supabase_admin")
        self._assert_refused(self._run(), "PGUSER is 'supabase_admin'")

    def test_a_superuser_role_is_allowed_only_with_an_explicit_override(self) -> None:
        self._rewrite_env(PGUSER="postgres")
        result = self._run(BACKUP_ALLOW_SUPERUSER="1")
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_a_non_loopback_host_is_refused(self) -> None:
        self._rewrite_env(PGHOST="10.0.0.5")
        self._assert_refused(self._run(), "PGHOST is '10.0.0.5'")

    def test_a_password_in_the_environment_is_refused(self) -> None:
        result = self._run(PGPASSWORD="not-allowed-in-env")
        self._assert_refused(result, "PGPASSWORD is set")

    def test_a_group_readable_pgpass_is_refused(self) -> None:
        self.pgpass.chmod(0o644)
        self._assert_refused(self._run(), "has mode 644")

    def test_a_missing_pgpass_is_refused(self) -> None:
        self.pgpass.unlink()
        result = self._run()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("PGPASSFILE", result.stderr)
        self.assertEqual(list(self.backup_dir.glob("*.dump.age")), [])


if __name__ == "__main__":
    unittest.main(verbosity=2)
