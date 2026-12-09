from __future__ import annotations

import importlib.util
import sys
import tempfile
import unittest
from pathlib import Path


MODULE_PATH = Path(__file__).with_name("policy.py")
_spec = importlib.util.spec_from_file_location("migration_policy", MODULE_PATH)
assert _spec and _spec.loader
policy = importlib.util.module_from_spec(_spec)
# dataclasses resolves the module by name while it builds the class, so the
# module has to be registered before its body executes.
sys.modules[_spec.name] = policy
_spec.loader.exec_module(policy)


class StatementSplitTest(unittest.TestCase):
    """The splitter is the part everything else trusts.

    If a semicolon inside a function body ends a statement, the body's own text
    becomes a statement of its own, and a line in a comment or a string can be
    read as SQL that was executed. Both directions matter: a missed break hides
    a real drop, and an invented one blocks a migration that is fine.
    """

    def test_semicolons_inside_a_dollar_body_do_not_split(self):
        sql = "create function f() returns int as $$ begin; return 1; end; $$ language plpgsql;\nselect 1;"
        statements = policy.split_statements(sql)
        self.assertEqual(2, len(statements))
        self.assertIn("create function", statements[0].text)
        self.assertEqual("select 1", statements[1].text)

    def test_semicolons_inside_strings_and_comments_do_not_split(self):
        sql = "insert into t values ('a;b');\n-- a comment; with a semicolon\nselect 2;"
        self.assertEqual(2, len(policy.split_statements(sql)))

    def test_statement_line_numbers_point_at_the_statement(self):
        sql = "-- header\n\nselect 1;\n\nselect 2;\n"
        statements = policy.split_statements(sql)
        self.assertEqual(3, statements[0].line)
        self.assertEqual(5, statements[1].line)


class DetectionTest(unittest.TestCase):
    def _findings(self, body: str, baseline: str = "") -> policy.Result:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "20260101000000_first.sql").write_text("select 1;\n", encoding="utf-8")
            (root / "20260202000000_change.sql").write_text(body, encoding="utf-8")
            (root / policy.BASELINE_NAME).write_text(baseline, encoding="utf-8")
            return policy.check(root)

    def codes(self, result: policy.Result) -> list[str]:
        return [finding.code for finding in result.violations]

    def test_each_rule_is_detected(self):
        cases = {
            "EC001": "alter table devices drop column legacy;",
            "EC002": "alter table devices rename column legacy to modern;",
            "EC003": "alter table devices alter column count type bigint;",
            "EC004": "alter table devices alter column name set not null;",
            "EC005": "drop table devices;",
            "EC006": "drop function rpc_old_v1();",
        }
        for code, statement in cases.items():
            with self.subTest(code=code):
                result = self._findings(statement)
                self.assertEqual([code], self.codes(result))

    def test_a_drop_that_the_same_file_recreates_is_not_a_break(self):
        """Drop-and-create in one migration commits as one transaction."""
        result = self._findings(
            "drop function public.rpc_old_v1();\n"
            "create function public.rpc_old_v1() returns int language sql as 'select 1';\n"
        )
        self.assertEqual([], self.codes(result))
        self.assertTrue(result.ok)

    def test_destructive_sql_in_a_comment_or_a_function_body_is_not_a_finding(self):
        """The negative control: text that merely says 'drop table' is not a drop."""
        result = self._findings(
            "-- we will drop table devices when the last phone upgrades\n"
            "create function public.note() returns text language sql as $fn$\n"
            "  select 'drop column legacy, drop table devices';\n"
            "$fn$;\n"
        )
        self.assertEqual([], self.codes(result))
        self.assertTrue(result.ok)

    def test_contract_marker_that_names_an_earlier_migration_is_accepted(self):
        result = self._findings(
            "-- pd-contract: 20260101000000 devices.legacy replaced by devices.modern, every\n"
            "-- phone on 0.31 or newer reported the new column before this ran.\n"
            "alter table devices drop column legacy;\n"
        )
        self.assertEqual([], self.codes(result))
        self.assertTrue(result.ok)

    def test_contract_marker_naming_a_later_migration_is_refused(self):
        result = self._findings(
            "-- pd-contract: 20260303000000 devices.legacy replaced by devices.modern before removal\n"
            "alter table devices drop column legacy;\n"
        )
        self.assertFalse(result.ok)
        problems = [problem for problem, _ in result.missing_markers]
        self.assertIn("unknown-expand-version", problems)

    def test_contract_marker_without_a_real_reason_is_refused(self):
        result = self._findings(
            "-- pd-contract: 20260101000000 cleanup\n"
            "alter table devices drop column legacy;\n"
        )
        problems = [problem for problem, _ in result.missing_markers]
        self.assertIn("thin-contract-reason", problems)

    def test_set_not_null_requires_a_backfill_note(self):
        bare = self._findings("alter table devices alter column name set not null;")
        self.assertIn("missing-backfill-marker", [problem for problem, _ in bare.missing_markers])

        noted = self._findings(
            "-- pd-backfill: name was copied from display_name for every existing row in the\n"
            "-- previous migration, and the column has had a default since then.\n"
            "alter table devices alter column name set not null;\n"
        )
        self.assertTrue(noted.ok)


class BaselineTest(unittest.TestCase):
    def _result(self, body: str, baseline: str) -> policy.Result:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "20260101000000_first.sql").write_text(body, encoding="utf-8")
            (root / policy.BASELINE_NAME).write_text(baseline, encoding="utf-8")
            return policy.check(root)

    def test_the_baseline_excuses_exactly_as_many_statements_as_it_says(self):
        body = "alter table a drop column b;\nalter table a drop column c;\n"
        one = self._result(body, "20260101000000 EC001 1 reviewed before the policy\n")
        self.assertEqual(1, len(one.grandfathers))
        self.assertEqual(1, len(one.violations))

        two = self._result(body, "20260101000000 EC001 2 reviewed before the policy\n")
        self.assertTrue(two.ok)

    def test_a_baseline_entry_whose_finding_is_gone_fails(self):
        """Silence is not the same as compliance."""
        result = self._result("select 1;\n", "20260101000000 EC005 1 removed in review\n")
        self.assertTrue(result.ok is False)
        self.assertEqual(["20260101000000 EC005"], result.stale_baseline)

    def test_a_malformed_baseline_line_is_an_error_not_a_silent_pass(self):
        with self.assertRaises(ValueError):
            self._result("select 1;\n", "20260101000000 EC005 not-a-count\n")


class RepositoryTest(unittest.TestCase):
    def test_the_real_migration_chain_passes_the_policy(self):
        """The gate that runs in CI, asserted here so a red check names itself."""
        result = policy.check()
        self.assertEqual([], [f"{finding.filename}:{finding.line}" for finding in result.violations])
        self.assertEqual([], result.missing_markers)
        self.assertEqual([], result.stale_baseline)


if __name__ == "__main__":
    unittest.main()
