#!/usr/bin/env python3
"""Prove the red-team suite can fail.

A security gate that has never reported a finding is a gate nobody has watched
work. Every attack in `tools/redteam/redteam.py` is therefore run twice here: once
against this repository, where it must come back BLOCKED, and once against a copy
whose defence has been broken on purpose, where it must come back BYPASSED.

The mutations are small and specific — an activity that forgets `SecureWindow`, a
verifier that returns early, a sweep whose plan line no longer matches its body —
because "break something and see" proves nothing about *which* rule fired. Each
case names the rule it is exercising.

Run with `python3 tools/test_redteam.py` (or `-v` for the case names).
"""

from __future__ import annotations

import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
sys.path.insert(0, str(HERE / "redteam"))
sys.path.insert(0, str(ROOT / "tools" / "redteam"))

import redteam as rt  # noqa: E402


def read(relative: str) -> str:
    return (ROOT / relative).read_text(encoding="utf-8")


def tree_from(relative_paths: list[str]) -> rt.MemoryTree:
    return rt.MemoryTree({name: read(name) for name in relative_paths})


def tap(*descriptions: str, failing: tuple[str, ...] = ()) -> str:
    lines = ["1..%d" % len(descriptions)]
    for index, description in enumerate(descriptions, start=1):
        prefix = "not ok" if description in failing else "ok"
        lines.append(f"{prefix} {index} - {description}")
    return "\n".join(lines) + "\n"


ALL_SWEEP = list(rt.SWEEP_REQUIRED)


class AuthorizationSweepTest(unittest.TestCase):
    def test_the_real_sweep_is_blocked(self) -> None:
        self.assertIsNone(rt._sweep_shape(rt.Tree(ROOT)), "the shipped sweep is internally consistent")

    def test_a_plan_that_disagrees_with_its_body_is_a_finding(self) -> None:
        broken = rt.MemoryTree(
            {
                rt.SWEEP: read(rt.SWEEP).replace(
                    "select extensions.plan(30)", "select extensions.plan(31)"
                )
            }
        )
        outcome = rt.authorization_sweep(broken, None, None)
        self.assertEqual(outcome.verdict, rt.BYPASSED)
        self.assertIn("plans 31 assertions", outcome.detail)

    def test_a_removed_assertion_is_a_finding(self) -> None:
        text = read(rt.SWEEP).replace(
            "export: a browser session cannot impersonate the phone", "export: whatever"
        )
        broken = rt.MemoryTree({rt.SWEEP: text})
        outcome = rt.authorization_sweep(broken, None, None)
        self.assertEqual(outcome.verdict, rt.BYPASSED)
        self.assertIn("export: a browser session cannot impersonate the phone", outcome.detail)

    def test_an_all_green_log_blocks(self) -> None:
        with tempfile.NamedTemporaryFile("w", suffix=".tap", delete=False) as handle:
            handle.write(tap(*ALL_SWEEP))
            path = handle.name
        try:
            outcome = rt.authorization_sweep(rt.Tree(ROOT), path, None)
        finally:
            os.unlink(path)
        self.assertEqual(outcome.verdict, rt.BLOCKED)

    def test_a_failing_log_is_a_finding(self) -> None:
        with tempfile.NamedTemporaryFile("w", suffix=".tap", delete=False) as handle:
            handle.write(tap(*ALL_SWEEP, failing=("location: a foreign device is not readable",)))
            path = handle.name
        try:
            outcome = rt.authorization_sweep(rt.Tree(ROOT), path, None)
        finally:
            os.unlink(path)
        self.assertEqual(outcome.verdict, rt.BYPASSED)
        self.assertIn("location: a foreign device is not readable", outcome.detail)

    def test_a_log_that_never_reached_the_assertion_is_unknown_not_a_pass(self) -> None:
        with tempfile.NamedTemporaryFile("w", suffix=".tap", delete=False) as handle:
            handle.write(tap(*(name for name in ALL_SWEEP if "nonce" not in name)))
            path = handle.name
        try:
            outcome = rt.authorization_sweep(rt.Tree(ROOT), path, None)
        finally:
            os.unlink(path)
        self.assertEqual(outcome.verdict, rt.UNKNOWN)

    def test_no_log_and_no_database_is_unknown(self) -> None:
        outcome = rt.authorization_sweep(rt.Tree(ROOT), None, None)
        self.assertEqual(outcome.verdict, rt.UNKNOWN)


class ReplayTest(unittest.TestCase):
    def test_a_replayed_nonce_that_succeeded_is_a_finding(self) -> None:
        names = list(ALL_SWEEP)
        with tempfile.NamedTemporaryFile("w", suffix=".tap", delete=False) as handle:
            handle.write(
                tap(*names, failing=("a replayed command nonce cannot become a second command",))
            )
            path = handle.name
        try:
            outcome = rt.replay(rt.Tree(ROOT), path, None)
        finally:
            os.unlink(path)
        self.assertEqual(outcome.verdict, rt.BYPASSED)

    def test_a_log_without_the_replay_assertions_is_unknown(self) -> None:
        with tempfile.NamedTemporaryFile("w", suffix=".tap", delete=False) as handle:
            handle.write(tap("something else entirely"))
            path = handle.name
        try:
            outcome = rt.replay(rt.Tree(ROOT), path, None)
        finally:
            os.unlink(path)
        self.assertEqual(outcome.verdict, rt.UNKNOWN)


class MirrorTrojanTest(unittest.TestCase):
    """The attack's own control is a clean fixture; the negative control is a blind verifier."""

    def test_a_blind_verifier_lets_the_trojan_through(self) -> None:
        if not shutil.which("jarsigner") or not shutil.which("keytool"):
            self.skipTest("jarsigner/keytool are not installed")
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch)
            shutil.copytree(ROOT / "deploy", root / "deploy")
            mirror = root / "deploy" / "fdroid-mirror.py"
            # The mutation: the verifier no longer verifies. Anything that still passes
            # here passed because the *attack* is toothless, not because the chain held.
            mirror.write_text(
                mirror.read_text(encoding="utf-8")
                + "\n\ndef verify_origin(repo_root, require_signer=None):  # noqa: F811 - the control\n"
                "    return None\n",
                encoding="utf-8",
            )
            outcome = rt.mirror_trojan(rt.Tree(root), root / "work")
        self.assertEqual(outcome.verdict, rt.BYPASSED, outcome.detail)
        self.assertIn("accepted", outcome.detail)


class MirrorDowngradeTest(unittest.TestCase):
    def test_a_gate_that_always_accepts_is_a_finding(self) -> None:
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch)
            (root / "tools").mkdir()
            gate = root / "tools" / "check-version-order.sh"
            gate.write_text("#!/usr/bin/env bash\nexit 0\n", encoding="utf-8")
            outcome = rt.mirror_downgrade(rt.Tree(root), root / "work")
        self.assertEqual(outcome.verdict, rt.BYPASSED)

    def test_a_missing_gate_is_unknown_not_a_pass(self) -> None:
        with tempfile.TemporaryDirectory() as scratch:
            outcome = rt.mirror_downgrade(rt.Tree(Path(scratch)), Path(scratch) / "work")
        self.assertEqual(outcome.verdict, rt.UNKNOWN)


class SecretAtRestTest(unittest.TestCase):
    def test_the_real_migrations_are_blocked(self) -> None:
        outcome = rt.secret_at_rest(rt.Tree(ROOT))
        self.assertEqual(outcome.verdict, rt.BLOCKED, outcome.detail)

    def test_a_plaintext_bearer_secret_is_a_finding(self) -> None:
        migrations = {
            name: read(name)
            for name in rt.Tree(ROOT).find(".sql")
            if name.startswith("supabase/migrations/")
        }
        key = "supabase/migrations/20261207140000_provisioning_tokens.sql"
        migrations[key] = migrations[key].replace(
            "token_hash bytea not null unique", "token text not null unique"
        )
        outcome = rt.secret_at_rest(rt.MemoryTree(migrations))
        self.assertEqual(outcome.verdict, rt.BYPASSED)
        self.assertIn("provisioning_tokens", outcome.detail)

    def test_a_private_key_column_is_a_finding(self) -> None:
        migrations = {
            name: read(name)
            for name in rt.Tree(ROOT).find(".sql")
            if name.startswith("supabase/migrations/")
        }
        key = next(iter(migrations))
        migrations[key] += "\n-- added by the control\ncreate table if not exists public.signing_keys (\n  private_key text not null\n);\n"
        outcome = rt.secret_at_rest(rt.MemoryTree(migrations))
        self.assertEqual(outcome.verdict, rt.BYPASSED)
        self.assertIn("private_key", outcome.detail)


class OverlayTapjackingTest(unittest.TestCase):
    ACTIVITY = "android/app/src/main/java/com/jeffers/phonediary/MainActivity.kt"
    WINDOW = "android/core-security/src/main/java/com/jeffers/phonediary/security/SecureWindow.kt"

    def test_the_real_sources_are_blocked(self) -> None:
        outcome = rt.overlay_tapjacking(rt.Tree(ROOT))
        self.assertEqual(outcome.verdict, rt.BLOCKED, outcome.detail)

    def test_an_activity_without_the_defence_is_a_finding(self) -> None:
        files = {
            name: read(name)
            for name in rt.Tree(ROOT).find(".kt")
            if "/src/main/java/" in name
        }
        # Match the call without its argument list: the activity passes `secure = true`,
        # and a mutation that no longer matches the source would leave the tree intact
        # while the assertion below still failed for the wrong reason.
        mutated = files[self.ACTIVITY].replace("SecureWindow.apply(this", "// removed")
        self.assertNotEqual(mutated, files[self.ACTIVITY], "the mutation matched nothing")
        files[self.ACTIVITY] = mutated
        outcome = rt.overlay_tapjacking(rt.MemoryTree(files))
        self.assertEqual(outcome.verdict, rt.BYPASSED)
        self.assertIn("MainActivity.kt", outcome.detail)

    def test_a_lost_tapjacking_filter_is_a_finding(self) -> None:
        files = {
            name: read(name)
            for name in rt.Tree(ROOT).find(".kt")
            if "/src/main/java/" in name
        }
        files[self.WINDOW] = files[self.WINDOW].replace(
            "view.filterTouchesWhenObscured = true", "view.isClickable = true"
        )
        outcome = rt.overlay_tapjacking(rt.MemoryTree(files))
        self.assertEqual(outcome.verdict, rt.BYPASSED)
        self.assertIn("touch pass-through", outcome.detail)


class CsrfCoverageTest(unittest.TestCase):
    def test_the_real_portal_is_blocked(self) -> None:
        outcome = rt.csrf_coverage(rt.Tree(ROOT))
        self.assertEqual(outcome.verdict, rt.BLOCKED, outcome.detail)

    def test_a_second_exemption_is_a_finding(self) -> None:
        files = {
            name: read(name)
            for name in rt.Tree(ROOT).find(".js")
            if name.startswith("portal/src/")
        }
        files["portal/src/lib/csrf.js"] = files["portal/src/lib/csrf.js"].replace(
            "[/^\\/attest(?:\\/challenge)?$/]", "[/^\\/attest(?:\\/challenge)?$/, /^\\/webhooks/]"
        )
        outcome = rt.csrf_coverage(rt.MemoryTree(files))
        self.assertEqual(outcome.verdict, rt.BYPASSED)
        self.assertIn("exemption", outcome.detail)

    def test_a_route_before_the_guard_is_a_finding(self) -> None:
        files = {
            name: read(name)
            for name in rt.Tree(ROOT).find(".js")
            if name.startswith("portal/src/")
        }
        index = files["portal/src/index.js"].replace('app.use("*", csrfGuard);', "")
        # Registering the guard *after* the routes is the mutation that matters: the
        # guard still exists, still runs, and never sees an earlier route.
        files["portal/src/index.js"] = index + '\napp.use("*", csrfGuard);\n'
        outcome = rt.csrf_coverage(rt.MemoryTree(files))
        self.assertEqual(outcome.verdict, rt.BYPASSED)


class ForgedSignatureTest(unittest.TestCase):
    """The signing module's own code, plus the phone's copy of the same rule."""

    DEVICE_TEST = "android/app/src/test/java/com/jeffers/phonediary/security/PolicyVerifierTest.kt"

    def signing_files(self) -> dict[str, str]:
        files = {
            name: read(name)
            for name in rt.Tree(ROOT).find(".mjs")
            if name.startswith("supabase/functions/sign-policy/")
        }
        files[self.DEVICE_TEST] = read(self.DEVICE_TEST)
        return files

    def test_the_real_verifier_is_blocked(self) -> None:
        import tempfile

        with tempfile.TemporaryDirectory() as scratch:
            outcome = rt.forged_policy_signature(rt.Tree(ROOT), Path(scratch))
        self.assertEqual(outcome.verdict, rt.BLOCKED, outcome.detail)

    def test_a_verifier_that_always_says_yes_is_a_finding(self) -> None:
        import tempfile

        files = self.signing_files()
        crypto = "supabase/functions/sign-policy/crypto.mjs"
        self.assertIn("return subtle.verify(", files[crypto])
        files[crypto] = files[crypto].replace("return subtle.verify(", "return true || subtle.verify(")
        with tempfile.TemporaryDirectory() as scratch:
            outcome = rt.forged_policy_signature(rt.MemoryTree(files), Path(scratch))
        self.assertEqual(outcome.verdict, rt.BYPASSED, outcome.detail)
        self.assertIn("edited_body", outcome.detail)

    def test_a_phone_that_stopped_pinning_the_tamper_case_is_unknown(self) -> None:
        import tempfile

        files = self.signing_files()
        files[self.DEVICE_TEST] = files[self.DEVICE_TEST].replace("changed byte", "altered payload")
        with tempfile.TemporaryDirectory() as scratch:
            outcome = rt.forged_policy_signature(rt.MemoryTree(files), Path(scratch))
        # UNKNOWN, not BLOCKED: the server half still refuses, but the claim about
        # the phone is not evidenced by anything this run read.
        self.assertEqual(outcome.verdict, rt.UNKNOWN, outcome.detail)
        self.assertIn("phone half is unproven", outcome.detail)


class StoredInjectionTest(unittest.TestCase):
    """A hostile name and a hostile diary row, through the real renderers."""

    def portal_files(self) -> dict[str, str]:
        tree = rt.Tree(ROOT)
        files = {
            name: read(name)
            for name in tree.find(".js")
            if name.startswith("portal/src/")
        }
        files["portal/package.json"] = read("portal/package.json")
        return files

    def test_the_real_portal_is_blocked(self) -> None:
        import tempfile

        with tempfile.TemporaryDirectory() as scratch:
            outcome = rt.stored_injection(rt.Tree(ROOT), Path(scratch))
        self.assertEqual(outcome.verdict, rt.BLOCKED, outcome.detail)

    def test_an_escaping_hole_in_the_page_is_a_finding(self) -> None:
        import re
        import tempfile

        files = self.portal_files()
        format_js = "portal/src/lib/format.js"
        files[format_js] = re.sub(
            r"export function escapeHtml\(text\) \{.*?\n\}",
            'export function escapeHtml(text) {\n  return String(text ?? "");\n}',
            files[format_js],
            count=1,
            flags=re.S,
        )
        with tempfile.TemporaryDirectory() as scratch:
            outcome = rt.stored_injection(rt.MemoryTree(files), Path(scratch))
        self.assertEqual(outcome.verdict, rt.BYPASSED, outcome.detail)
        self.assertIn("as markup", outcome.detail)

    def test_a_formula_left_in_the_csv_is_a_finding(self) -> None:
        import re
        import tempfile

        files = self.portal_files()
        export_js = "portal/src/lib/export.js"
        files[export_js] = re.sub(
            r"export function sanitizeCell\(value\) \{.*?\n\}",
            'export function sanitizeCell(value) {\n  return value === null || value === undefined ? "" : String(value);\n}',
            files[export_js],
            count=1,
            flags=re.S,
        )
        with tempfile.TemporaryDirectory() as scratch:
            outcome = rt.stored_injection(rt.MemoryTree(files), Path(scratch))
        self.assertEqual(outcome.verdict, rt.BYPASSED, outcome.detail)
        self.assertIn("CSV cell begins with", outcome.detail)


class VerificationChainTest(unittest.TestCase):
    """ADV-7 / ADV-8 / ADV-9 against the offline verifier (W12-02F).

    The four attacks run `tools/verify-family-chain.mjs` on bundles emitted by
    `tools/verify-chain-fixtures.mjs`. The broken tree makes the verifier answer that every
    bundle is fine (`exitCodeFor` returns EXIT.OK), which is the exact failure each attack
    exists to detect.
    """

    FILES = (
        rt.CHAIN_VERIFIER,
        rt.CHAIN_FIXTURES,
        "portal/src/views/pages-audit.js",
        "android/app/src/main/java/com/jeffers/phonediary/update/PackageReleaseGate.kt",
    )
    ATTACKS = (
        ("RT-ADV7-01", rt.chain_rewrite_fork),
        ("RT-ADV7-02", rt.server_only_unenroll),
        ("RT-ADV8-01", rt.synthetic_event_and_covert_read),
        ("RT-ADV9-01", rt.child_repudiation),
    )

    def repo_tree(self) -> rt.MemoryTree:
        return rt.MemoryTree({name: read(name) for name in self.FILES})

    def broken_tree(self) -> rt.MemoryTree:
        files = {name: read(name) for name in self.FILES}
        verifier = files[rt.CHAIN_VERIFIER]
        self.assertIn("function exitCodeFor(findings) {", verifier)
        files[rt.CHAIN_VERIFIER] = verifier.replace(
            "function exitCodeFor(findings) {",
            "function exitCodeFor(findings) {\n  return EXIT.OK;",
            1,
        )
        return rt.MemoryTree(files)

    def test_every_attack_is_blocked_on_the_real_repository(self) -> None:
        for attack_id, attack in self.ATTACKS:
            with self.subTest(attack=attack_id), tempfile.TemporaryDirectory() as scratch:
                outcome = attack(self.repo_tree(), Path(scratch))
            self.assertEqual(outcome.verdict, rt.BLOCKED, f"{attack_id}: {outcome.detail}")

    def test_every_attack_bypasses_a_verifier_that_always_accepts(self) -> None:
        for attack_id, attack in self.ATTACKS:
            with self.subTest(attack=attack_id), tempfile.TemporaryDirectory() as scratch:
                outcome = attack(self.broken_tree(), Path(scratch))
            self.assertEqual(outcome.verdict, rt.BYPASSED, f"{attack_id}: {outcome.detail}")

    def test_a_missing_verifier_is_unknown_not_a_pass(self) -> None:
        for attack_id, attack in self.ATTACKS:
            with self.subTest(attack=attack_id), tempfile.TemporaryDirectory() as scratch:
                outcome = attack(rt.MemoryTree({}), Path(scratch))
            self.assertEqual(outcome.verdict, rt.UNKNOWN, f"{attack_id}: {outcome.detail}")


class CatalogueTest(unittest.TestCase):
    def test_ids_are_unique_and_severities_are_real(self) -> None:
        ids = [attack.id for attack in rt.ATTACKS]
        self.assertEqual(len(ids), len(set(ids)))
        self.assertTrue({attack.severity for attack in rt.ATTACKS} <= {"P0", "P1", "P2"})

    def test_every_attack_is_named_in_the_threat_model(self) -> None:
        model = read("docs/15-threat-model.md")
        for attack in rt.ATTACKS:
            self.assertIn(attack.id, model, f"{attack.id} is not in docs/15-threat-model.md")

    def test_the_threat_model_names_no_attack_that_does_not_exist(self) -> None:
        model = read("docs/15-threat-model.md")
        documented = set(__import__("re").findall(r"RT-[A-Z]{3}-\d{2}", model))
        implemented = {attack.id for attack in rt.ATTACKS}
        self.assertEqual(documented - implemented, set(), "the model cites an attack the suite does not run")


class ExitCodeTest(unittest.TestCase):
    """The three verdicts have to reach the exit code, or CI cannot act on them."""

    def run_cli(self, *args: str) -> subprocess.CompletedProcess:
        return subprocess.run(
            [sys.executable, str(HERE / "redteam" / "redteam.py"), *args],
            capture_output=True,
            text=True,
            timeout=300,
            check=False,
        )

    def test_a_bypassed_attack_exits_one(self) -> None:
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch)
            (root / "tools").mkdir()
            (root / "tools" / "check-version-order.sh").write_text("#!/usr/bin/env bash\nexit 0\n")
            result = self.run_cli("--only", "RT-SUP-02", "--root", str(root))
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)

    def test_an_unrunnable_attack_exits_three(self) -> None:
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch)
            (root / "supabase" / "tests").mkdir(parents=True)
            shutil.copy(ROOT / rt.SWEEP, root / rt.SWEEP)
            empty_tap = root / "empty.tap"
            empty_tap.write_text("1..0\n")
            result = self.run_cli("--only", "RT-DB-01", "--root", str(root), "--tap", str(empty_tap))
        self.assertEqual(result.returncode, 3, result.stdout + result.stderr)

    def test_an_unknown_id_exits_two(self) -> None:
        result = self.run_cli("--only", "RT-NOPE-99")
        self.assertEqual(result.returncode, 2)

    def test_a_json_report_carries_every_field_the_model_claims(self) -> None:
        with tempfile.TemporaryDirectory() as scratch:
            out = Path(scratch) / "report.json"
            md = Path(scratch) / "report.md"
            result = self.run_cli("--only", "RT-AND-01", "--json", str(out), "--markdown", str(md))
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            report = json.loads(out.read_text(encoding="utf-8"))
            row = report["attacks"][0]
            for field in ("id", "tier", "adversary", "stride", "severity", "verdict", "detail"):
                self.assertIn(field, row)
            self.assertIn("RT-AND-01", md.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main(verbosity=2)
