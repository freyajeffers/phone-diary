#!/usr/bin/env python3
"""Negative-control tests for tools/check-privacy-claims.py."""

from __future__ import annotations

import importlib.util
from pathlib import Path
import sys
import unittest

TOOLS_DIR = Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location("check_privacy_claims", TOOLS_DIR / "check-privacy-claims.py")
assert SPEC is not None and SPEC.loader is not None
MOD = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = MOD
SPEC.loader.exec_module(MOD)


class PrivacyClaimsDriftTest(unittest.TestCase):
    def setUp(self) -> None:
        self.base = MOD.read_tree(MOD.ROOT)

    def _mutate(self, **overrides: str) -> dict[str, str]:
        tree = dict(self.base)
        tree.update(overrides)
        return tree

    def test_repository_baseline_passes(self) -> None:
        findings = MOD.check_tree(self.base)
        self.assertEqual(findings, [], f"Expected aligned repository to pass, got: {findings}")

    def test_detects_live_capabilities(self) -> None:
        caps = MOD.detect_capabilities(self.base)
        self.assertTrue(caps.media_capture)
        self.assertTrue(caps.call_log_raw)
        self.assertTrue(caps.sms_raw_and_body)
        self.assertTrue(caps.unredacted_screen_text)

    def test_rejects_onboarding_no_media_claim(self) -> None:
        original = self.base[MOD.ONBOARDING_PATH]
        updated = original.replace(
            "You can see everything that is recorded. ",
            "You can see everything that is recorded. The app cannot record audio or video, and cannot take screenshots. ",
        )
        self.assertNotEqual(updated, original)
        mutated = self._mutate(**{MOD.ONBOARDING_PATH: updated})
        findings = MOD.check_tree(mutated)
        self.assertTrue(any(f.rule == "P1" for f in findings), f"Expected P1 finding, got: {findings}")

    def test_rejects_onboarding_missing_30s_limit(self) -> None:
        mutated = self._mutate(
            **{
                MOD.ONBOARDING_PATH: self.base[MOD.ONBOARDING_PATH].replace("30 seconds", "short clips")
            }
        )
        findings = MOD.check_tree(mutated)
        self.assertTrue(any(f.rule == "P1" and "30 seconds" in f.problem for f in findings), findings)

    def test_rejects_readme_never_records_audio_or_video(self) -> None:
        mutated = self._mutate(
            **{MOD.README_PATH: self.base[MOD.README_PATH] + "\nIt never records audio or video.\n"}
        )
        findings = MOD.check_tree(mutated)
        self.assertTrue(any(f.rule == "P2" and f.path == MOD.README_PATH for f in findings), findings)

    def test_rejects_privacy_md_no_raw_phone_number(self) -> None:
        mutated = self._mutate(
            **{
                MOD.PRIVACY_PATH: self.base[MOD.PRIVACY_PATH]
                + "\nNo raw phone number and no contact name is written.\n"
            }
        )
        findings = MOD.check_tree(mutated)
        self.assertTrue(any(f.rule == "P3" and f.path == MOD.PRIVACY_PATH for f in findings), findings)

    def test_rejects_privacy_md_never_bodies_never_raw_peers(self) -> None:
        mutated = self._mutate(
            **{
                MOD.PRIVACY_PATH: self.base[MOD.PRIVACY_PATH].replace(
                    "call log details (raw phone numbers",
                    "the metadata row in §2 — never bodies, never raw peers (raw phone numbers",
                )
            }
        )
        findings = MOD.check_tree(mutated)
        rules = {f.rule for f in findings}
        self.assertIn("P3", rules)
        self.assertIn("P4", rules)

    def test_rejects_manifest_metadata_only_comment(self) -> None:
        mutated = self._mutate(
            **{
                MOD.MANIFEST_PATH: self.base[MOD.MANIFEST_PATH]
                + "\n<!-- Metadata-only communication collection. Bodies, audio and raw peer values are never read. -->\n"
            }
        )
        findings = MOD.check_tree(mutated)
        rules = {f.rule for f in findings}
        self.assertIn("P3", rules)
        self.assertIn("P4", rules)

    def test_rejects_privacy_md_no_message_content(self) -> None:
        mutated = self._mutate(
            **{
                MOD.PRIVACY_PATH: self.base[MOD.PRIVACY_PATH]
                + "\n- The content of messages, emails, or calls.\n"
            }
        )
        findings = MOD.check_tree(mutated)
        self.assertTrue(any(f.rule == "P4" and f.path == MOD.PRIVACY_PATH for f in findings), findings)

    def test_rejects_onboarding_missing_comms_disclosure(self) -> None:
        mutated = self._mutate(
            **{
                MOD.ONBOARDING_PATH: self.base[MOD.ONBOARDING_PATH]
                .replace("Call logs and SMS messages:", "Other events:")
                .replace("phone numbers", "identifiers")
                .replace("message bodies", "summaries")
            }
        )
        findings = MOD.check_tree(mutated)
        rules = {f.rule for f in findings}
        self.assertIn("P3", rules)
        self.assertIn("P4", rules)

    def test_rejects_readme_never_reads_password_fields(self) -> None:
        mutated = self._mutate(
            **{MOD.README_PATH: self.base[MOD.README_PATH] + "\nIt never reads password fields.\n"}
        )
        findings = MOD.check_tree(mutated)
        self.assertTrue(any(f.rule == "P5" and f.path == MOD.README_PATH for f in findings), findings)

    def test_rejects_privacy_md_password_skip_claim(self) -> None:
        mutated = self._mutate(
            **{
                MOD.PRIVACY_PATH: self.base[MOD.PRIVACY_PATH]
                + "\n- Keystrokes typed into password fields. Screen text skips them.\n"
            }
        )
        findings = MOD.check_tree(mutated)
        self.assertTrue(any(f.rule == "P5" and f.path == MOD.PRIVACY_PATH for f in findings), findings)

    def test_rejects_app_guard_stale_password_kdoc(self) -> None:
        mutated = self._mutate(
            **{
                MOD.APP_GUARD_PATH: self.base[MOD.APP_GUARD_PATH].replace(
                    "a blocked app is skipped before any traversal",
                    "password fields are skipped before their text is read",
                )
            }
        )
        findings = MOD.check_tree(mutated)
        self.assertTrue(any(f.rule == "P5" and f.path == MOD.APP_GUARD_PATH for f in findings), findings)

    def test_allows_password_skip_claim_when_gather_text_guards_is_password(self) -> None:
        guarded = self.base[MOD.APP_GUARD_PATH].replace(
            "if (node == null || depth > 25 || out.isFull) return",
            "if (node == null || depth > 25 || out.isFull || node.isPassword) return",
        ).replace(
            "a blocked app is skipped before any traversal",
            "password fields are skipped before their text is read",
        )
        mutated = self._mutate(**{MOD.APP_GUARD_PATH: guarded})
        findings = MOD.check_tree(mutated)
        self.assertFalse(any(f.rule == "P5" for f in findings), f"Expected no P5 when guarded, got: {findings}")


if __name__ == "__main__":
    unittest.main()
