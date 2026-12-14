#!/usr/bin/env python3
"""Source rules for `tools/backup/verify-restore.sh`, one negative control each (R12-SC-04).

The drill decrypts the whole diary onto a host that also holds the real database, so the
properties that matter are structural: a pinned image, an artifact verified before it is
trusted, a password generated per run, and no plaintext dump anywhere on disk. Each rule
here is broken in a copy of the script and the rule is asserted to notice.
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "tools" / "backup" / "verify-restore.sh"

CONTINUES = chr(92)


def code_only(text: str) -> str:
    return "\n".join(line for line in text.splitlines() if not line.lstrip().startswith("#"))


def command_blocks(text: str) -> list[list[str]]:
    lines = text.splitlines()
    blocks: list[list[str]] = []
    index = 0
    while index < len(lines):
        block = [lines[index]]
        while block[-1].rstrip().endswith((CONTINUES, "|")) and index + 1 < len(lines):
            index += 1
            block.append(lines[index])
        blocks.append(block)
        index += 1
    return blocks


def image_is_pinned(text: str) -> list[str]:
    problems = []
    default = re.search(r'RESTORE_IMAGE_DEFAULT="([^"]+)"', text)
    if default is None:
        problems.append("no default image: a caller-supplied tag would be whatever the tag names")
    elif "@sha256:" not in default.group(1):
        problems.append("the default restore image is not pinned by digest")
    if '!= *"@sha256:"*' not in text:
        problems.append("a supplied RESTORE_IMAGE is not required to carry a digest")
    return problems


def plaintext_never_touches_disk(text: str) -> list[str]:
    problems = []
    if "mktemp" in text:
        problems.append("a temporary file is created: the decrypted dump must stay in the pipe")
    decrypt = [block for block in command_blocks(text) if any("age --decrypt" in line for line in block)]
    if not decrypt:
        problems.append("no decryption step found")
        return problems
    joined = "\n".join("\n".join(block) for block in decrypt)
    if "--output" in joined:
        problems.append("age writes the plaintext to a file instead of streaming it")
    if "pg_restore" not in joined:
        problems.append("pg_restore does not read straight from the decryption pipe")
    return problems


def the_artifact_is_verified_first(text: str) -> list[str]:
    problems = []
    if 'sha256sum -- "$artifact"' not in text:
        problems.append("the artifact's SHA-256 is never computed")
    hash_at = text.find('sha256sum -- "$artifact"')
    decrypt_at = text.find("age --decrypt")
    if hash_at == -1 or decrypt_at == -1 or hash_at > decrypt_at:
        problems.append("the digest is checked after the artifact is decrypted")
    if "PD_ALLOW_UNVERIFIED_ARTIFACT" not in text:
        problems.append("an artifact with no recorded digest is neither verified nor refused")
    return problems


def the_password_is_ephemeral(text: str) -> list[str]:
    problems = []
    if "/dev/urandom" not in text:
        problems.append("the throwaway password is not generated per run")
    if re.search(r"POSTGRES_PASSWORD=\"?(supabase|postgres|password)", text):
        problems.append("a fixed password is used for the throwaway cluster")
    if "unset drill_password" not in text:
        problems.append("the generated password is left in the environment")
    return problems


RULES = (
    ("pinned-image", image_is_pinned),
    ("streaming", plaintext_never_touches_disk),
    ("verified-first", the_artifact_is_verified_first),
    ("ephemeral-password", the_password_is_ephemeral),
)


class VerifyRestoreRulesTest(unittest.TestCase):
    def setUp(self) -> None:
        self.text = code_only(SCRIPT.read_text(encoding="utf-8"))

    def test_the_real_script_keeps_every_rule(self) -> None:
        for name, rule in RULES:
            with self.subTest(rule=name):
                self.assertEqual([], rule(self.text))

    def test_a_tag_instead_of_a_digest_is_noticed(self) -> None:
        broken = self.text.replace(
            "@sha256:8630950b489ecc70563300180287a98c192a4a48f5ae00b4febdaeea1abe85de", "", 1
        )
        self.assertTrue(image_is_pinned(broken))

    def test_a_temporary_dump_file_is_noticed(self) -> None:
        broken = self.text.replace(
            'age --decrypt --identity "$BACKUP_IDENTITY_FILE" "$artifact" |',
            'plain="$(mktemp)"; age --decrypt --identity "$BACKUP_IDENTITY_FILE" --output "$plain" "$artifact";',
            1,
        )
        self.assertTrue(plaintext_never_touches_disk(broken))

    def test_a_missing_digest_check_is_noticed(self) -> None:
        broken = self.text.replace('actual_sha256="$(sha256sum -- "$artifact" | cut -d\' \' -f1)"', "", 1)
        self.assertTrue(the_artifact_is_verified_first(broken))

    def test_a_fixed_password_is_noticed(self) -> None:
        broken = self.text.replace(
            'drill_password="$(od -An -tx1 -N24 /dev/urandom | tr -d \' \\n\')"',
            'drill_password="postgres"',
            1,
        )
        self.assertTrue(the_password_is_ephemeral(broken))


if __name__ == "__main__":
    unittest.main()
