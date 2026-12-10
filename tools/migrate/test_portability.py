from __future__ import annotations

import importlib.util
import sys
import tempfile
import unittest
from pathlib import Path


MODULE_PATH = Path(__file__).with_name("portability.py")
_spec = importlib.util.spec_from_file_location("portability", MODULE_PATH)
assert _spec and _spec.loader
portability = importlib.util.module_from_spec(_spec)
sys.modules[_spec.name] = portability
_spec.loader.exec_module(portability)


class SeamDetectionTest(unittest.TestCase):
    def _scan(self, files: dict[str, str]):
        directory = tempfile.mkdtemp(prefix="pd-portability-")
        root = Path(directory)
        for relative, body in files.items():
            path = root / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(body, encoding="utf-8")
        return root, {report.seam.id: report for report in portability.scan(root)}

    def test_each_seam_is_found_where_the_migrations_would_use_it(self):
        cases = {
            "auth-uid": ("supabase/migrations/20260101000000_x.sql", "create policy p using (auth.uid() = id);"),
            "auth-users": ("supabase/migrations/20260101000000_x.sql", "insert into auth.users (id) values (gen_random_uuid());"),
            "api-roles": ("supabase/migrations/20260101000000_x.sql", "grant select on public.devices to authenticated;"),
            "pg-cron": ("supabase/migrations/20260101000000_x.sql", "select cron.schedule('pd_retention', '0 */6 * * *', 'select 1');"),
            "pg-net": ("supabase/migrations/20260101000000_x.sql", "select net.http_post(url := 'http://x');"),
            "pgvector": ("supabase/migrations/20260101000000_x.sql", "alter table e add column v vector(768);"),
            "vault-secrets": ("supabase/migrations/20260101000000_x.sql", "select decrypted_secret from vault.decrypted_secrets;"),
            "postgrest-rpc": ("portal/src/lib/queries.js", 'const { data } = await client.rpc("rpc_device_usage_v1", {});'),
            "gotrue-auth": ("portal/src/routes/public.js", 'await fetch(`${config.supabaseUrl}/auth/v1/health`);'),
            "edge-functions": ("portal/src/routes/commands.js", 'await fetch(`${config.functionsUrl}/sign-policy`, {});'),
        }
        for seam_id, (relative, body) in cases.items():
            with self.subTest(seam=seam_id):
                _root, reports = self._scan({relative: body})
                self.assertEqual(1, len(reports[seam_id].occurrences))

    def test_the_control_case_produces_nothing(self):
        """A tree with no Supabase usage reports no seams, so the scan can be empty."""
        _root, reports = self._scan({"supabase/migrations/20260101000000_x.sql": "select 1;\n"})
        self.assertEqual([], [seam for seam, report in reports.items() if report.occurrences])

    def test_an_unreadable_file_is_skipped_not_fatal(self):
        directory = tempfile.mkdtemp(prefix="pd-portability-")
        root = Path(directory)
        (root / "supabase" / "migrations").mkdir(parents=True)
        (root / "supabase" / "migrations" / "binary.sql").write_bytes(b"\xff\xfe\x00auth.uid()")
        (root / "supabase" / "migrations" / "20260101000000_x.sql").write_text(
            "select auth.uid();\n", encoding="utf-8"
        )
        reports = {report.seam.id: report for report in portability.scan(root)}
        self.assertEqual(1, len(reports["auth-uid"].occurrences))


class RunbookCoverageTest(unittest.TestCase):
    def _covered(self, runbook_body: str) -> set[str]:
        directory = tempfile.mkdtemp(prefix="pd-portability-doc-")
        path = Path(directory) / "runbook.md"
        path.write_text(runbook_body, encoding="utf-8")
        return portability.runbook_coverage(path)

    def test_markers_are_read_from_the_prose(self):
        covered = self._covered("| `seam:auth-uid` | x | y |\n| `seam:pg-cron` | x | y |\n")
        self.assertEqual({"auth-uid", "pg-cron"}, covered)

    def test_an_absent_runbook_covers_nothing(self):
        self.assertEqual(set(), portability.runbook_coverage(Path("/nonexistent/runbook.md")))

    def test_the_repository_runbook_covers_every_seam_in_use(self):
        """The gate: a seam the code uses and the runbook ignores fails CI."""
        reports = portability.scan()
        documented = portability.runbook_coverage(portability.RUNBOOK)
        used = {report.seam.id for report in reports if report.occurrences}
        self.assertEqual(set(), used - documented)

    def test_every_declared_seam_still_matches_something(self):
        """A scanner entry that no longer matches anything is a stale claim.

        The runbook may keep documenting a seam the code stopped using (the
        document should stay true for the migration that removed it), but the
        scanner entry itself has to be current or it is describing a tree that
        no longer exists.
        """
        reports = portability.scan()
        unused = [report.seam.id for report in reports if not report.occurrences]
        self.assertEqual([], unused)


if __name__ == "__main__":
    unittest.main()
