#!/usr/bin/env python3
"""Inventory every place the schema leans on a Supabase-provided seam.

The promise in `docs/ops/postgres-portability-runbook.md` is that hosted
Supabase can be replaced by a self-hosted Postgres without a factory reset on any
enrolled phone. That promise is only as good as the list of things that would
have to be replaced, so this script produces the list from the source instead of
from memory.

It scans the migrations, the Edge Functions and the portal for the seams the
platform supplies — `auth.uid()` and the JWT claims behind it, the `anon` /
`authenticated` roles, `pg_cron`, `pg_net`, `pgvector`, PostgREST's `rpc()`,
GoTrue's `/auth/v1` endpoints and the Edge Function URL — and prints what each
one is replaced with.

With `--strict` it also reads the runbook and fails when a detected seam has no
`seam:<id>` marker in it. That is the check that keeps the document honest: a
seam the code uses and the runbook does not mention is a seam nobody can move on
the day the 500 MB cap is reached.

Usage:
    python3 tools/migrate/portability.py            # inventory
    python3 tools/migrate/portability.py --strict   # fail on an undocumented seam
    python3 tools/migrate/portability.py --json

Exit status: 0 clean, 1 an undocumented seam (with --strict), 2 unreadable input.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
RUNBOOK = REPO_ROOT / "docs" / "ops" / "postgres-portability-runbook.md"


@dataclass(frozen=True)
class Seam:
    id: str
    title: str
    pattern: str
    roots: tuple[str, ...]
    suffix: str
    portable: str


SEAMS: tuple[Seam, ...] = (
    Seam(
        "auth-uid",
        "auth.uid() / auth.jwt() in SQL",
        r"\bauth\.(?:uid|jwt|role)\s*\(",
        ("supabase/migrations",),
        ".sql",
        "the same two SQL functions over request.jwt.claims, fed by the portal instead of PostgREST",
    ),
    Seam(
        "auth-users",
        "auth.users (GoTrue's user table)",
        r"\bauth\.users\b",
        ("supabase/migrations", "supabase/tests"),
        ".sql",
        "a users table in the app schema; the portal owns sign-in and writes it",
    ),
    Seam(
        "api-roles",
        "anon / authenticated / service_role",
        r"\b(?:to|from|grant|revoke\s+\S+\s+on\s+\S+\s+from)\s+(?:anon|authenticated|service_role)\b",
        ("supabase/migrations",),
        ".sql",
        "the same three NOLOGIN roles, created by the first migration",
    ),
    Seam(
        "pg-cron",
        "pg_cron (cron.schedule)",
        r"\bcron\.(?:schedule|unschedule)\b",
        ("supabase/migrations",),
        ".sql",
        "systemd timers calling the same job_* functions through psql",
    ),
    Seam(
        "pg-net",
        "pg_net (net.http_post)",
        r"\bnet\.http_post\b",
        ("supabase/migrations",),
        ".sql",
        "a portal endpoint the systemd timer calls, or curl from the same timer",
    ),
    Seam(
        "pgvector",
        "pgvector (vector / halfvec columns)",
        r"\b(?:vector|halfvec)\s*\(\s*\d+\s*\)",
        ("supabase/migrations",),
        ".sql",
        "the pgvector extension, installed by the image or CREATE EXTENSION",
    ),
    Seam(
        "vault-secrets",
        "Supabase Vault (vault.decrypted_secrets)",
        r"\bvault\.(?:decrypted_secrets|secrets)\b",
        ("supabase/migrations",),
        ".sql",
        "an app_settings table readable only by the owner, or database-level settings",
    ),
    Seam(
        "postgrest-rpc",
        "PostgREST rpc() from the portal",
        r"\.rpc\(\s*[\"'`]rpc_",
        ("portal/src",),
        ".js",
        "PostgREST is open source and stays; otherwise the same call becomes one SQL statement",
    ),
    Seam(
        "gotrue-auth",
        "GoTrue /auth/v1 endpoints",
        r"/auth/v1/",
        ("portal/src",),
        ".js",
        "the portal's own session store (it already keeps server-side sessions)",
    ),
    Seam(
        "edge-functions",
        "Edge Functions (/functions/v1)",
        r"/functions/v1|functionsUrl",
        ("portal/src", "supabase/functions"),
        "*",
        "plain portal routes; the policy signing key moves to the portal host",
    ),
    Seam(
        "storage-objects",
        "Supabase Storage (/storage/v1/object/…)",
        r"/storage/v1/(?:object|bucket)",
        ("portal/src",),
        ".js",
        "the same signatures over any private S3-compatible bucket, or the portal streaming the object "
        "through an audited route when there is no object store at all",
    ),
)


@dataclass
class Occurrence:
    path: Path
    line: int
    text: str


@dataclass
class SeamReport:
    seam: Seam
    occurrences: list[Occurrence] = field(default_factory=list)
    root: Path = REPO_ROOT

    @property
    def files(self) -> list[str]:
        seen: list[str] = []
        for occurrence in self.occurrences:
            try:
                relative = str(occurrence.path.relative_to(self.root))
            except ValueError:
                relative = str(occurrence.path)
            if relative not in seen:
                seen.append(relative)
        return seen


def _iter_files(root: Path, roots: tuple[str, ...], suffix: str) -> list[Path]:
    files: list[Path] = []
    for relative_root in roots:
        base = root / relative_root
        if not base.exists():
            continue
        for path in sorted(base.rglob("*")):
            if not path.is_file():
                continue
            if suffix != "*" and path.suffix != suffix:
                continue
            files.append(path)
    return files


def scan(root: Path = REPO_ROOT) -> list[SeamReport]:
    reports: list[SeamReport] = []
    for seam in SEAMS:
        pattern = re.compile(seam.pattern)
        report = SeamReport(seam, root=root)
        for path in _iter_files(root, seam.roots, seam.suffix):
            try:
                lines = path.read_text(encoding="utf-8").splitlines()
            except (OSError, UnicodeDecodeError):
                continue
            for number, line in enumerate(lines, start=1):
                if pattern.search(line):
                    report.occurrences.append(Occurrence(path, number, line.strip()[:120]))
        reports.append(report)
    return reports


def runbook_coverage(runbook: Path) -> set[str]:
    if not runbook.exists():
        return set()
    text = runbook.read_text(encoding="utf-8")
    return set(re.findall(r"seam:([a-z0-9-]+)", text))


def render(reports: list[SeamReport], documented: set[str]) -> str:
    lines = ["Supabase seams in this tree, and what replaces each one:", ""]
    width = max(len(report.seam.id) for report in reports) + 2
    for report in reports:
        count = len(report.occurrences)
        mark = "documented" if report.seam.id in documented else "UNDOCUMENTED"
        lines.append(f"  {report.seam.id:<{width}} {count:>4} hit(s)  [{mark}]  {report.seam.title}")
        if count:
            lines.append(f"  {'':<{width}} replaced by: {report.seam.portable}")
            for occurrence in report.occurrences[:2]:
                try:
                    relative = occurrence.path.relative_to(REPO_ROOT)
                except ValueError:
                    relative = occurrence.path
                lines.append(f"  {'':<{width}} e.g. {relative}:{occurrence.line}")
    used = {report.seam.id for report in reports if report.occurrences}
    missing = sorted(used - documented)
    lines.append("")
    if missing:
        lines.append(f"seams used and not documented: {', '.join(missing)}")
        lines.append(f"add a `seam:<id>` line for each to {RUNBOOK.relative_to(REPO_ROOT)}")
    else:
        lines.append(f"every seam in use is documented in {RUNBOOK.relative_to(REPO_ROOT)}")
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Inventory Supabase seams and check the portability runbook covers them.")
    parser.add_argument("--strict", action="store_true", help="fail when a seam in use is not in the runbook")
    parser.add_argument("--json", action="store_true", help="machine-readable output")
    parser.add_argument("--runbook", type=Path, default=RUNBOOK)
    args = parser.parse_args(argv)

    try:
        reports = scan()
        documented = runbook_coverage(args.runbook)
    except OSError as error:
        print(f"portability: {error}", file=sys.stderr)
        return 2

    used = {report.seam.id for report in reports if report.occurrences}
    missing = sorted(used - documented)

    if args.json:
        print(
            json.dumps(
                {
                    "seams": [
                        {
                            "id": report.seam.id,
                            "title": report.seam.title,
                            "occurrences": len(report.occurrences),
                            "files": report.files,
                            "portable": report.seam.portable,
                            "documented": report.seam.id in documented,
                        }
                        for report in reports
                    ],
                    "undocumented": missing,
                    "ok": not missing,
                },
                indent=2,
            )
        )
    else:
        print(render(reports, documented))

    if args.strict and missing:
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
