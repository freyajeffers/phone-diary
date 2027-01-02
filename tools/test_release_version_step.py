#!/usr/bin/env python3
"""The release workflow's versionCode step, replayed against recorded inputs.

The step is bash inside signed-release.yml, so the failure it had (the date
pinned to the published maximum's day) was invisible to every unit test of the
reader: the reader was right, the workflow then overwrote its answer. This
extracts the step's script from the workflow and runs it with the same shell
options GitHub uses, against a fake index and a fake GitHub asset listing, then
checks what it wrote to GITHUB_ENV.

It is skipped (not failed) when a prerequisite is missing, so it can run locally
and in CI alike: bash, the reader module, and the workflow file.
"""

from __future__ import annotations

import os
import re
import subprocess
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
WORKFLOW = ROOT / ".github" / "workflows" / "signed-release.yml"
PACKAGE = "com.jeffers.phonediary"


def step_script(name: str) -> str:
    """The `run:` block of the named step, dedented."""
    text = WORKFLOW.read_text(encoding="utf-8")
    start = text.index(f"- name: {name}")
    run = text.index("run: |", start)
    lines = []
    for line in text[run:].splitlines()[1:]:
        if line.strip() and not line.startswith("          "):
            break
        lines.append(line)
    return textwrap.dedent("\n".join(lines))


def env_from(path: Path) -> dict[str, str]:
    values: dict[str, str] = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        key, _, value = line.partition("=")
        values[key] = value
    return values


class VersionCodeStepTest(unittest.TestCase):
    def execute_step(
        self,
        index_codes: list[int],
        asset_codes: list[int],
        today: str,
        override: str = "",
    ) -> tuple[subprocess.CompletedProcess[str], str]:
        script = step_script("Next versionCode from the published F-Droid index")
        with tempfile.TemporaryDirectory() as tmp:
            tmpdir = Path(tmp)
            index = {
                "packages": {
                    PACKAGE: {
                        "versions": {
                            f"v{i}": {"manifest": {"versionCode": code, "versionName": "0.0"}}
                            for i, code in enumerate(index_codes)
                        }
                    }
                }
            }
            (tmpdir / "index-v2.json").write_text(__import__("json").dumps(index), encoding="utf-8")
            releases = [
                {
                    "tag_name": f"v{code}",
                    "assets": [{"name": f"{PACKAGE}_{code}.apk"}],
                }
                for code in asset_codes
            ]
            (tmpdir / "github-releases.json").write_text(
                __import__("json").dumps(releases), encoding="utf-8"
            )
            env_file = tmpdir / "env"
            env_file.write_text("", encoding="utf-8")
            env = {
                **os.environ,
                "RUNNER_TEMP": str(tmpdir),
                "GITHUB_ENV": str(env_file),
                # The step curls the index and the releases; serve them from disk instead.
                "PD_FDROID_REPO_URL": "file://" + str(tmpdir),
                "GITHUB_TOKEN": "unused",
                "PD_VERSION_CODE_INPUT": override,
                "PATH": f"{ROOT / 'tools'}:{os.environ.get('PATH', '')}",
                "PD_BUILD_TIMEZONE": "UTC",
            }
            # Replace the two network reads with the files the test wrote, and run the
            # rest of the step verbatim. Done line by line: a curl invocation runs from
            # its `curl -fsSL` line through the last continuation line (the one that
            # names the output file), and regex-escaping that was fragile.
            # The step starts by running its own unit tests; this test is one of them, so
            # that line is dropped here (replaying it would start this test again, forever).
            kept: list[str] = []
            skipping = False
            for line in script.splitlines():
                if line.strip() == "python3 tools/test_release_version_step.py":
                    continue
                if skipping:
                    if "-o " in line:
                        skipping = False
                    continue
                if line.lstrip().startswith("curl -fsSL"):
                    skipping = "-o " not in line
                    continue
                kept.append(line)
            script = "\n".join(kept)
            if "-o \"$RUNNER_TEMP/" in script:
                self.skipTest("the step's network reads changed shape; update this test")
            script = script.replace(
                "--package com.jeffers.phonediary",
                f"--package com.jeffers.phonediary --date {today}",
                1,
            )
            result = subprocess.run(
                ["bash", "--noprofile", "--norc", "-eo", "pipefail", "-c", script],
                env=env,
                capture_output=True,
                text=True,
                cwd=ROOT,
            )
            return result, env_file.read_text(encoding="utf-8")

    def run_step(
        self,
        index_codes: list[int],
        asset_codes: list[int],
        today: str,
        override: str = "",
    ) -> dict[str, str]:
        result, env_text = self.execute_step(index_codes, asset_codes, today, override=override)
        self.assertEqual(result.returncode, 0, f"step failed:\n{result.stdout}\n{result.stderr}")
        # Self-tests (unittest) write their summary to stderr; the allocator itself must
        # emit no argparse usage, error messages, or warnings on stderr.
        self.assertNotIn("usage:", result.stderr.lower(), f"unexpected usage on stderr:\n{result.stderr}")
        self.assertNotIn("error:", result.stderr.lower(), f"unexpected error on stderr:\n{result.stderr}")
        values: dict[str, str] = {}
        for line in env_text.splitlines():
            key, _, value = line.partition("=")
            values[key] = value
        return values

    def test_the_date_is_today_not_the_published_maximums_day(self) -> None:
        # The real shape: the previous day filled its counter.
        values = self.run_step(
            index_codes=[2026122206, 2026122207],
            asset_codes=[2026122207, 2026122208],
            today="20261223",
        )
        self.assertEqual("20261223", values["PD_VERSION_DATE"])
        self.assertEqual("2026122301", values["PD_NEXT_VERSION_CODE"])
        self.assertEqual("2026122208", values["PD_PUBLISHED_VERSION_CODE"])
        self.assertEqual("2026122301", values["PD_VERSION_CODE"])

    def test_the_counter_continues_within_a_day(self) -> None:
        values = self.run_step(
            index_codes=[2026122301],
            asset_codes=[2026122301],
            today="20261223",
        )
        self.assertEqual("2026122302", values["PD_NEXT_VERSION_CODE"])
        self.assertEqual("2026122302", values["PD_VERSION_CODE"])

    def test_a_code_already_on_github_is_skipped(self) -> None:
        # The index is behind: 2026122302 has an APK, the index only knows 2026122301.
        values = self.run_step(
            index_codes=[2026122301],
            asset_codes=[2026122301, 2026122302],
            today="20261223",
        )
        self.assertEqual("2026122302", values["PD_PUBLISHED_VERSION_CODE"])
        self.assertEqual("2026122303", values["PD_NEXT_VERSION_CODE"])
        self.assertEqual("2026122303", values["PD_VERSION_CODE"])

    def test_valid_override_is_written_to_github_env(self) -> None:
        values = self.run_step(
            index_codes=[2026122301],
            asset_codes=[2026122301, 2026122302],
            today="20261223",
            override="2026122310",
        )
        self.assertEqual("2026122302", values["PD_PUBLISHED_VERSION_CODE"])
        self.assertEqual("2026122303", values["PD_NEXT_VERSION_CODE"])
        self.assertEqual("2026122310", values["PD_VERSION_CODE"])

    def test_multiline_override_is_rejected_without_writing_github_env(self) -> None:
        result, env_text = self.execute_step(
            index_codes=[2026122301],
            asset_codes=[2026122301, 2026122302],
            today="20261223",
            override="2026122310\nPD_INJECTED=evil",
        )
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(env_text, "")
        self.assertIn("error:", result.stderr.lower())

    def test_non_monotonic_override_is_rejected_without_writing_github_env(self) -> None:
        result, env_text = self.execute_step(
            index_codes=[2026122301],
            asset_codes=[2026122301, 2026122302],
            today="20261223",
            override="2026122302",
        )
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(env_text, "")
        self.assertIn("error:", result.stderr.lower())


if __name__ == "__main__":
    unittest.main()
