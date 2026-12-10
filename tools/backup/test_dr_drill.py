import os
import subprocess
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
DRILL = HERE / "dr-drill.sh"
SECRETS = HERE / "backup-secrets.sh"


def _write(path: Path, body: str, mode: int = 0o600) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(body, encoding="utf-8")
    path.chmod(mode)
    return path


def _config(directory: Path, **overrides: str | None) -> Path:
    values: dict[str, str | None] = {
        "BACKUP_DIR": str(directory / "backups"),
        "BACKUP_IDENTITY_FILE": str(directory / "identity.txt"),
        "PGDATABASE": "postgres",
        "DB_CONTAINER": "pd-source",
    }
    values.update(overrides)
    body = "\n".join(f"{key}={value}" for key, value in values.items() if value is not None)
    return _write(directory / "backup.env", body + "\n")


class DrillPreflightTest(unittest.TestCase):
    """The drill reads configuration and artifacts before it touches anything.

    These are the failures that would otherwise be discovered after a restore:
    a missing artifact, an unreadable identity, an empty vault. Each one has to
    stop the drill before the first container starts.
    """

    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="pd-drill-test-"))
        (self.tmp / "backups").mkdir()
        _write(self.tmp / "identity.txt", "# created: now\nAGE-SECRET-KEY-TEST\n")
        self.env = _config(self.tmp)
        # A docker that records being called and then fails: the dry run must
        # never reach it, which is how "nothing was restored" is proven.
        self.bin = self.tmp / "bin"
        self.bin.mkdir()
        self.marker = self.tmp / "docker-called"
        _write(
            self.bin / "docker",
            f"#!/usr/bin/env bash\necho \"$@\" >> {self.marker}\nexit 1\n",
            mode=0o755,
        )

    def run_drill(self, *args: str, env: dict | None = None) -> subprocess.CompletedProcess:
        environment = {
            "PATH": f"{self.bin}:{os.environ['PATH']}",
            "BACKUP_ENV": str(self.env),
            "TMPDIR": str(self.tmp),
        }
        if env:
            environment.update(env)
        return subprocess.run(
            ["bash", str(DRILL), *args],
            capture_output=True,
            text=True,
            env=environment,
            timeout=60,
        )

    def test_dry_run_needs_no_docker_and_lists_the_plan(self):
        _write(self.tmp / "backups" / "pd-20261209T000000Z.dump.age", "encrypted")
        _write(self.tmp / "backups" / "pd-keys-20261209T000000Z.tar.age", "encrypted")

        result = self.run_drill("--dry-run")

        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("DRY RUN", result.stdout)
        self.assertIn("verify_audit_chain", result.stdout)
        self.assertFalse(self.marker.exists(), "the dry run started a container")

    def test_a_missing_dump_stops_before_any_container(self):
        result = self.run_drill("--dry-run")
        self.assertEqual(1, result.returncode)
        self.assertIn("no encrypted database dump", result.stderr)

    def test_a_missing_keys_archive_stops_without_a_vault(self):
        _write(self.tmp / "backups" / "pd-20261209T000000Z.dump.age", "encrypted")
        result = self.run_drill("--dry-run")
        self.assertEqual(1, result.returncode)
        self.assertIn("no keys archive", result.stderr)

    def test_an_unreadable_identity_stops_the_drill(self):
        _write(self.tmp / "backups" / "pd-20261209T000000Z.dump.age", "encrypted")
        _write(self.tmp / "backups" / "pd-keys-20261209T000000Z.tar.age", "encrypted")
        (self.tmp / "identity.txt").chmod(0o000)
        result = self.run_drill("--dry-run")
        self.assertEqual(1, result.returncode)
        self.assertIn("identity file is unreadable", result.stderr)

    def test_an_unreadable_config_is_named_not_guessed(self):
        self.env.unlink()
        result = self.run_drill("--dry-run")
        self.assertEqual(1, result.returncode)
        self.assertIn("cannot read config", result.stderr)

    def test_an_unknown_argument_is_a_usage_error(self):
        result = self.run_drill("--restore-everything")
        self.assertEqual(2, result.returncode)
        self.assertIn("unknown argument", result.stderr)


class SecretsBackupTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="pd-secrets-test-"))
        keygen = subprocess.run(["age-keygen", "-o", str(self.tmp / "age.key")], capture_output=True, text=True)
        if keygen.returncode != 0:
            self.skipTest("age-keygen is not installed")
        self.recipient = ""
        for line in (self.tmp / "age.key").read_text(encoding="utf-8").splitlines():
            if line.startswith("# public key:"):
                self.recipient = line.split(":", 1)[1].strip()

    def run_backup(self, *, vault: Path | None) -> subprocess.CompletedProcess:
        env_file = _config(
            self.tmp,
            BACKUP_AGE_PUBLIC_KEY=self.recipient,
            BACKUP_SECRETS_DIR=str(vault) if vault else None,
        )
        return subprocess.run(
            ["bash", str(SECRETS)],
            capture_output=True,
            text=True,
            env={"PATH": os.environ["PATH"], "BACKUP_ENV": str(env_file)},
            timeout=60,
        )

    def test_an_empty_vault_is_refused_rather_than_archived(self):
        vault = self.tmp / "vault"
        vault.mkdir()
        result = self.run_backup(vault=vault)
        self.assertEqual(1, result.returncode)
        self.assertIn("refusing to write an empty archive", result.stderr)
        self.assertEqual([], list((self.tmp / "backups").glob("*.tar.age")))

    def test_the_archive_round_trips_and_is_owner_only(self):
        vault = self.tmp / "vault"
        _write(vault / "policy-signing.pem", "PRIVATE-KEY-MATERIAL\n")
        _write(vault / "breakglass.kek", "k" * 48 + "\n")

        result = self.run_backup(vault=vault)
        self.assertEqual(0, result.returncode, result.stderr)

        archives = list((self.tmp / "backups").glob("pd-keys-*.tar.age"))
        self.assertEqual(1, len(archives))
        self.assertEqual(0o600, archives[0].stat().st_mode & 0o777)

        extracted = self.tmp / "extracted"
        extracted.mkdir()
        # The archive is the vault directory by name; decrypt and extract it.
        subprocess.run(
            ["age", "--decrypt", "--identity", str(self.tmp / "age.key"),
             "--output", str(self.tmp / "keys.tar"), str(archives[0])],
            check=True,
        )
        subprocess.run(["tar", "-xzf", str(self.tmp / "keys.tar"), "-C", str(extracted)], check=True)
        restored = extracted / "vault"
        self.assertEqual("PRIVATE-KEY-MATERIAL\n", (restored / "policy-signing.pem").read_text())
        self.assertEqual("k" * 48 + "\n", (restored / "breakglass.kek").read_text())


if __name__ == "__main__":
    unittest.main()
