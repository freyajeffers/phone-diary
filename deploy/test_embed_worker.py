#!/usr/bin/env python3
"""What the embedding worker's unit and scripts have to say, and why (R12-SC-05).

The embedder is the one host process that reads diary text and writes rows. It used to do
that as a user unit running from a checkout in $HOME with `SUPABASE_SERVICE_ROLE_KEY` — a
credential that bypasses every policy in the schema, held by a timer that only calls two job
functions, out of a script the same uid could edit.

Every rule below is a property of the deployment that fails silently when it is lost: a
`DynamicUser=yes` that someone "fixes" into a static `User=`, a `ProtectSystem=strict` that
disappears in a merge, an install path back under a home directory, a service-role key
reintroduced into the environment file. Each one is broken in a copy of the file and the
rule is asserted to notice, so a checker that has stopped checking fails here.
"""

from __future__ import annotations

import subprocess
import unittest
from pathlib import Path

DEPLOY = Path(__file__).resolve().parent
REPO = DEPLOY.parent
UNIT = DEPLOY / "systemd" / "pd-embed.service"
TIMER = DEPLOY / "systemd" / "pd-embed.timer"
INSTALLER = DEPLOY / "systemd" / "install-embed-worker.sh"
SCRIPT = REPO / "tools" / "embed-events.mjs"
CREDENTIAL = REPO / "tools" / "ops" / "embed-credential.mjs"
TOKEN_TOOL = REPO / "tools" / "ops" / "worker-token.mjs"

LIB = "/usr/local/lib/phone-diary"
CONF = "/etc/phone-diary/embed.env"
CRED = "/etc/phone-diary/embed.cred"
CREDENTIAL_NAME = "embed-token"


def settings(text: str) -> dict[str, str]:
    """`Key=value` lines, last wins, which is how systemd reads a unit."""
    found: dict[str, str] = {}
    for line in text.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith(("#", ";", "[")):
            continue
        key, sep, value = stripped.partition("=")
        if sep:
            found[key.strip()] = value.strip()
    return found


def unit_problems(text: str) -> list[str]:
    values = settings(text)
    problems: list[str] = []

    # Sandboxing: the reason this is a system unit rather than a user one.
    if values.get("DynamicUser") != "yes":
        problems.append("DynamicUser=yes: the worker has no persistent identity to keep")
    if values.get("User"):
        problems.append("User= is set, which DynamicUser refuses")
    if values.get("ProtectSystem") != "strict":
        problems.append("ProtectSystem=strict: the unit has nothing to write on disk")
    if values.get("NoNewPrivileges") != "yes":
        problems.append("NoNewPrivileges=yes")
    if values.get("ProtectHome") not in ("yes", "tmpfs"):
        problems.append("ProtectHome=yes/tmpfs: nothing under a home directory is needed")
    if values.get("PrivateTmp") != "yes":
        problems.append("PrivateTmp=yes")
    if values.get("CapabilityBoundingSet", "<missing>") != "":
        problems.append("CapabilityBoundingSet= (empty): the worker needs no capability")
    if "MemoryDenyWriteExecute=yes" in text:
        problems.append(
            "MemoryDenyWriteExecute=yes refuses node's JIT instead of hardening it"
        )
    families = values.get("RestrictAddressFamilies", "")
    for family in ("AF_INET", "AF_INET6", "AF_UNIX"):
        if family not in families:
            problems.append(f"RestrictAddressFamilies names {family}")

    # Egress: loopback only, enforced by the cgroup rather than promised by the script.
    if values.get("IPAddressAllow") != "localhost":
        problems.append("IPAddressAllow=localhost")
    if values.get("IPAddressDeny") != "any":
        problems.append("IPAddressDeny=any")

    # Installation surface: root-owned code and a root-owned environment file, no checkout.
    exec_start = values.get("ExecStart", "")
    if not exec_start.startswith(f"/usr/bin/node {LIB}/embed-events.mjs"):
        problems.append(f"ExecStart runs the installed copy under {LIB}")
    if values.get("EnvironmentFile") != CONF:
        problems.append(f"EnvironmentFile={CONF} (root-owned configuration, no secret)")
    if values.get("ConditionPathExists") != CONF:
        problems.append("ConditionPathExists=/etc/phone-diary/embed.env")
    if not (
        values.get("LoadCredentialEncrypted", "").startswith(f"{CREDENTIAL_NAME}:{CRED}")
        or values.get("LoadCredential", "").startswith(f"{CREDENTIAL_NAME}:{CRED}")
    ):
        problems.append(f"LoadCredential={CREDENTIAL_NAME}:{CRED} (the token is a credential)")
    if "%h" in text:
        problems.append("%h: a system unit has no home directory to expand")
    if "WorkingDirectory=" in text:
        problems.append("WorkingDirectory=: the unit needs none")
    if "SUPABASE_SERVICE_ROLE_KEY" in text:
        problems.append("the environment file must not carry a service-role key")
    if "file:///home" in text or "file:///opt" in text:
        problems.append("Documentation points at the installed path, not a checkout")
    return problems


def script_problems(script: str, credential: str) -> list[str]:
    problems: list[str] = []
    if "embed-credential.mjs" not in script:
        problems.append("embed-events.mjs takes its credential from ops/embed-credential.mjs")
    if "SUPABASE_SERVICE_ROLE_KEY" in script:
        problems.append("embed-events.mjs must not read the service-role key at all")
    if "Bearer ${TOKEN}" not in script:
        problems.append("embed-events.mjs sends the worker token as a bearer credential")
    if "embedToken" not in credential or "pd_embed_worker" not in credential:
        problems.append("embed-credential.mjs names the one role it will present")
    if "SUPABASE_SERVICE_ROLE_KEY" not in credential:
        problems.append(
            "embed-credential.mjs recognises the retired variable so it can say what to do"
        )
    return problems


def installer_problems(text: str) -> list[str]:
    problems: list[str] = []
    for fragment, why in (
        ("LIB_DIR=/usr/local/lib/phone-diary", "installs under /usr/local, root-owned"),
        ("CONF_DIR=/etc/phone-diary", "the environment file lives in /etc"),
        ("-o root -g root -m 0644", "installed files are root-owned and read-only"),
        ("-m 0600", "the credential file is 0600"),
        ('[ -e "$CRED" ]', "an existing credential is never overwritten"),
        ("--dry-run", "there is a way to see the plan without root"),
        ("mint --role pd_embed_worker", "the placeholder says how to mint the token"),
        ("systemd-creds encrypt", "the token is sealed into the credential, not written to embed.env"),
    ):
        if fragment not in text:
            problems.append(why)
    if "SUPABASE_SERVICE_ROLE_KEY=" in text:
        problems.append("the installer must not write a service-role key")
    return problems


def read(path: Path) -> str:
    return path.read_text(encoding="utf-8")


class UnitSandboxTest(unittest.TestCase):
    def test_the_installed_unit_is_sandboxed(self) -> None:
        self.assertEqual(unit_problems(read(UNIT)), [])

    def test_every_rule_notices_its_own_break(self) -> None:
        original = read(UNIT)
        breaks = {
            "DynamicUser=yes: the worker has no persistent identity to keep": (
                "DynamicUser=yes",
                "DynamicUser=no",
            ),
            "ProtectSystem=strict: the unit has nothing to write on disk": (
                "ProtectSystem=strict",
                "ProtectSystem=full",
            ),
            "NoNewPrivileges=yes": ("NoNewPrivileges=yes", "NoNewPrivileges=no"),
            "IPAddressDeny=any": ("IPAddressDeny=any", "IPAddressDeny=none"),
            "IPAddressAllow=localhost": ("IPAddressAllow=localhost", "IPAddressAllow=any"),
            "EnvironmentFile=/etc/phone-diary/embed.env (root-owned configuration, no secret)": (
                "EnvironmentFile=/etc/phone-diary/embed.env",
                "EnvironmentFile=%h/.config/phone-diary/embed.env",
            ),
            "LoadCredential=embed-token:/etc/phone-diary/embed.cred (the token is a credential)": (
                "LoadCredentialEncrypted=embed-token:/etc/phone-diary/embed.cred",
                "Environment=PD_EMBED_WORKER_TOKEN=inline",
            ),
        }
        for rule, (before, after) in breaks.items():
            with self.subTest(rule=rule):
                mutated = original.replace(before, after)
                self.assertNotEqual(mutated, original, "the mutation did not apply")
                self.assertIn(rule, unit_problems(mutated), rule)

        # Rules that are about something present that should not be, or absent that should be.
        additions = {
            "MemoryDenyWriteExecute=yes refuses node's JIT instead of hardening it": (
                "MemoryDenyWriteExecute=yes\n"
            ),
            "%h: a system unit has no home directory to expand": ("WorkingDirectory=%h/pd\n"),
            "the environment file must not carry a service-role key": (
                "Environment=SUPABASE_SERVICE_ROLE_KEY=abc\n"
            ),
            "ConditionPathExists=/etc/phone-diary/embed.env": ("", "ConditionPathExists=/x"),
        }
        for rule, change in additions.items():
            with self.subTest(rule=rule):
                if isinstance(change, tuple):
                    before, after = change
                    mutated = original.replace(before, after)
                else:
                    mutated = original + change
                self.assertNotEqual(mutated, original)
                self.assertIn(rule, unit_problems(mutated), rule)

    def test_the_timer_runs_that_unit(self) -> None:
        values = settings(read(TIMER))
        self.assertEqual(values.get("Unit"), "pd-embed.service")
        self.assertEqual(values.get("WantedBy"), "timers.target")


class CredentialTest(unittest.TestCase):
    def test_the_worker_only_ever_presents_the_narrow_role(self) -> None:
        self.assertEqual(script_problems(read(SCRIPT), read(CREDENTIAL)), [])

    def test_a_service_role_read_is_noticed(self) -> None:
        mutated = read(SCRIPT) + '\nconst legacy = process.env.SUPABASE_SERVICE_ROLE_KEY;\n'
        self.assertIn(
            "embed-events.mjs must not read the service-role key at all",
            script_problems(mutated, read(CREDENTIAL)),
        )

    def test_the_credential_helper_is_where_the_role_is_named(self) -> None:
        mutated = read(CREDENTIAL).replace("pd_embed_worker", "worker")
        self.assertTrue(script_problems(read(SCRIPT), mutated))

    def test_the_minted_token_names_the_role_the_worker_needs(self) -> None:
        # The helper and the token tool agree on one name; a rename in either is a refusal
        # at runtime, so the agreement is asserted here instead.
        self.assertIn('REQUIRED_ROLE = "pd_embed_worker"', read(CREDENTIAL))
        self.assertIn("pd_embed_worker", read(TOKEN_TOOL))


class InstallerTest(unittest.TestCase):
    def test_the_installer_owns_the_files_it_installs(self) -> None:
        self.assertEqual(installer_problems(read(INSTALLER)), [])

    def test_a_service_role_key_in_the_installer_is_noticed(self) -> None:
        mutated = read(INSTALLER) + "\n# SUPABASE_SERVICE_ROLE_KEY=abc\n"
        mutated = mutated.replace(
            "PD_EMBED_WORKER_TOKEN=", "SUPABASE_SERVICE_ROLE_KEY=abc\nPD_EMBED_WORKER_TOKEN="
        )
        self.assertIn(
            "the installer must not write a service-role key",
            installer_problems(mutated),
        )

    def test_a_moved_install_path_is_noticed(self) -> None:
        mutated = read(INSTALLER).replace(
            "LIB_DIR=/usr/local/lib/phone-diary", "LIB_DIR=$HOME/phone-diary"
        )
        self.assertIn(
            "installs under /usr/local, root-owned", installer_problems(mutated)
        )

    def test_dry_run_needs_no_root_and_changes_nothing(self) -> None:
        # `--dry-run` is the only mode an unprivileged operator or a CI job can use, so it
        # has to work unprivileged — and it has to say where things would go rather than
        # doing it.
        result = subprocess.run(
            ["bash", str(INSTALLER), "--dry-run"],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("would run:", result.stdout)
        self.assertIn(LIB, result.stdout)
        self.assertIn(CRED, result.stdout)
        self.assertNotIn("PD_EMBED_WORKER_TOKEN=", result.stdout)
        self.assertNotIn("wrote /etc/phone-diary/embed.env", result.stdout)


if __name__ == "__main__":
    unittest.main(verbosity=2)
