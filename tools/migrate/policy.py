#!/usr/bin/env python3
"""Expand-and-contract policy for the Phone Diary migration chain.

A phone in the field upgrades on its own schedule. Between the moment a migration
is applied and the moment every enrolled APK has been rebuilt, two shapes of
client talk to the same database: the new one and the old one. A migration that
renames, retypes or removes something the old client still sends is therefore not
a schema change, it is a remote outage for every phone that has not updated.

This script holds the line that keeps that from happening by accident. It reads
`supabase/migrations/*.sql`, splits each file into statements, and looks for the
statement shapes that break an old reader or writer:

  EC001  drop column                     the old reader's SELECT and INSERT break
  EC002  rename column/table             the old client's name no longer resolves
  EC003  alter column ... type           values arrive in the old type
  EC004  set not null                    rows written by the old client are refused
  EC005  drop table                      everything the old client asks for is gone
  EC006  drop function/type/view         a versioned RPC disappears

Removing something is allowed — eventually it has to happen. It is allowed only
as the second half of a deliberate two-phase change, declared in the migration
file itself:

  -- pd-contract: 20261209130000 drop devices.legacy_columns after every phone
  --              reports >= 0.31; expand shipped in 20261209130000.

The marker names the migration that added the new shape. `check()` verifies that
the named migration exists and comes earlier, so a "contract" cannot be written
for an expansion that was never shipped. The same idea applies to the other
tightening step, `set not null`, with `-- pd-backfill: <how the column was
filled>`: a not-null column is only safe once every existing row has a value.

History is not rewritten. Migrations that predate the policy are listed in
`supabase/migrations/.expand-contract-baseline`, one `<version> <code>` pair per
line with the reason it was accepted, and are reported as grandfathered. Every
line in that file has to still match a real finding: a baseline that outlives
its finding is a rule that quietly stopped applying, so `--check` fails on a
stale entry too.

Usage:
    python3 tools/migrate/policy.py --check          # exit 1 on any new finding
    python3 tools/migrate/policy.py --report         # human-readable inventory
    python3 tools/migrate/policy.py --json           # machine-readable

Exit status: 0 clean, 1 policy violations, 2 the policy could not be read.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_MIGRATIONS = REPO_ROOT / "supabase" / "migrations"
BASELINE_NAME = ".expand-contract-baseline"


@dataclass(frozen=True)
class Rule:
    code: str
    title: str
    guidance: str
    marker: str


RULES: tuple[Rule, ...] = (
    Rule(
        "EC001",
        "drop column",
        "keep the column, stop reading it, and drop it in a later contract migration",
        "pd-contract",
    ),
    Rule(
        "EC002",
        "rename column or table",
        "add the new name, dual-write or backfill, and remove the old name in a later contract migration",
        "pd-contract",
    ),
    Rule(
        "EC003",
        "alter column type",
        "add a new column of the new type, backfill it, and switch readers over before dropping the old one",
        "pd-contract",
    ),
    Rule(
        "EC004",
        "set not null",
        "backfill every row first; the marker says how",
        "pd-backfill",
    ),
    Rule(
        "EC005",
        "drop table",
        "stop reading the table, keep the data, and drop it in a later contract migration",
        "pd-contract",
    ),
    Rule(
        "EC006",
        "drop function, type or view",
        "publish the replacement first (rpc_x_v2) and keep rpc_x_v1 until no phone calls it",
        "pd-contract",
    ),
)

_RULE_BY_CODE = {rule.code: rule for rule in RULES}

# Patterns run against a statement with comments removed and runs of whitespace
# collapsed to one space, lowercased. They are deliberately narrow: a false
# positive here teaches people to add markers without reading them.
_PATTERNS: tuple[tuple[str, re.Pattern[str]], ...] = (
    ("EC001", re.compile(r"\balter\s+table\s+(?:if\s+exists\s+)?[a-z0-9_\.\"]+\s+drop\s+column\b")),
    ("EC002", re.compile(r"\balter\s+table\s+(?:if\s+exists\s+)?[a-z0-9_\.\"]+\s+rename\s+(?:column|to)\b")),
    ("EC003", re.compile(r"\balter\s+table\s+(?:if\s+exists\s+)?[a-z0-9_\.\"]+\s+alter\s+(?:column\s+)?[a-z0-9_\"]+\s+(?:set\s+data\s+)?type\b")),
    ("EC004", re.compile(r"\balter\s+table\s+(?:if\s+exists\s+)?[a-z0-9_\.\"]+\s+alter\s+(?:column\s+)?[a-z0-9_\"]+\s+set\s+not\s+null\b")),
    ("EC005", re.compile(r"\bdrop\s+table\b")),
    ("EC006", re.compile(r"\bdrop\s+(?:function|type|domain|view|materialized\s+view)\b")),
)

_CONTRACT_MARKER = re.compile(r"--\s*pd-contract:\s*(?P<version>\d{14})\s+(?P<reason>\S.*)")
_BACKFILL_MARKER = re.compile(r"--\s*pd-backfill:\s*(?P<reason>\S.*)")

# A drop that is undone in the same file is one transaction to every client, so
# the object never appears absent. These shapes recreate what they removed.
_RECREATE = re.compile(r"\bcreate\s+(?:or\s+replace\s+)?(?:function|type|domain|view|materialized\s+view)\s+([a-z0-9_\.\"]+)")
_DROP_OBJECT = re.compile(r"\bdrop\s+(?:function|type|domain|view|materialized\s+view)\s+(?:if\s+exists\s+)?([a-z0-9_\.\"]+)")


@dataclass(frozen=True)
class Statement:
    text: str
    line: int


@dataclass
class Finding:
    version: str
    filename: str
    line: int
    code: str
    statement: str
    grandfathered: bool = False
    declared: bool = False


@dataclass
class Result:
    findings: list[Finding] = field(default_factory=list)
    stale_baseline: list[str] = field(default_factory=list)
    missing_markers: list[tuple[str, str]] = field(default_factory=list)

    @property
    def violations(self) -> list[Finding]:
        """Breakage nobody declared: the only thing that fails the gate."""
        return [f for f in self.findings if not f.grandfathered and not f.declared]

    @property
    def grandfathers(self) -> list[Finding]:
        return [finding for finding in self.findings if finding.grandfathered]

    @property
    def contracts(self) -> list[Finding]:
        """Removal steps that carry a reviewed declaration — the second half."""
        return [finding for finding in self.findings if finding.declared]

    @property
    def ok(self) -> bool:
        return not self.violations and not self.missing_markers and not self.stale_baseline


def split_statements(sql: str) -> list[Statement]:
    """Split SQL into statements, skipping comments, strings and dollar bodies.

    A function body is `... $$ ... $$`, and inside it semicolons end statements
    that are not the outer statement. Splitting naively on `;` would report the
    body of every `create function` as a dozen statements, each of which could
    then match a destructive pattern that is only text in a string.
    """
    statements: list[Statement] = []
    buffer: list[str] = []
    line = 1
    start_line = 1
    index = 0
    length = len(sql)
    dollar_tag: str | None = None
    state = "code"
    pending_start = True

    while index < length:
        char = sql[index]
        nxt = sql[index + 1] if index + 1 < length else ""

        if char == "\n":
            line += 1

        if state == "code":
            if char == "-" and nxt == "-":
                state = "line_comment"
                index += 2
                continue
            if char == "/" and nxt == "*":
                state = "block_comment"
                index += 2
                continue
            if char == "'":
                if pending_start:
                    start_line = line
                    pending_start = False
                state = "single"
                buffer.append(char)
                index += 1
                continue
            if char == '"':
                if pending_start:
                    start_line = line
                    pending_start = False
                state = "double"
                buffer.append(char)
                index += 1
                continue
            if char == "$":
                match = re.match(r"\$[A-Za-z_0-9]*\$", sql[index:])
                if match:
                    if pending_start:
                        start_line = line
                        pending_start = False
                    dollar_tag = match.group(0)
                    state = "dollar"
                    buffer.append(dollar_tag)
                    index += len(dollar_tag)
                    continue
            if char == ";":
                text = "".join(buffer).strip()
                if text:
                    statements.append(Statement(text, start_line))
                buffer = []
                pending_start = True
                index += 1
                continue
            if not char.isspace() and pending_start:
                start_line = line
                pending_start = False
            buffer.append(" " if char.isspace() else char)
            index += 1
            continue

        if state == "line_comment":
            if char == "\n":
                state = "code"
                buffer.append(" ")
            index += 1
            continue

        if state == "block_comment":
            if char == "*" and nxt == "/":
                state = "code"
                index += 2
                continue
            index += 1
            continue

        if state in ("single", "double"):
            if state == "single" and char == "'" and nxt == "'":
                buffer.append("?")
                index += 2
                continue
            if state == "double" and char == '"' and nxt == '"':
                buffer.append(nxt)
                index += 2
                continue
            if (state == "single" and char == "'") or (state == "double" and char == '"'):
                state = "code"
                buffer.append(char)
                index += 1
                continue
            # String contents are replaced: a notice or a comment stored as text
            # that happens to say "drop table" is not a drop, and the patterns
            # below must not read it as one. Double-quoted identifiers are kept
            # because a table can legitimately be called "Order".
            buffer.append("?" if state == "single" else char)
            index += 1
            continue

        # state == "dollar": everything is body text until the tag closes it, and
        # body text never reaches the patterns — a function that mentions a drop
        # in a notice is not performing one.
        if not dollar_tag:
            state = "code"
            continue
        if sql.startswith(dollar_tag, index):
            buffer.append(dollar_tag)
            index += len(dollar_tag)
            state = "code"
            continue
        index += 1
        continue

    trailing = "".join(buffer).strip()
    if trailing:
        statements.append(Statement(trailing, start_line))

    del pending_start
    return statements


def normalize(text: str) -> str:
    return re.sub(r"\s+", " ", text).strip().lower()


def _markers(sql: str, pattern: re.Pattern[str]) -> list[re.Match[str]]:
    return list(pattern.finditer(sql))


def analyze_file(path: Path) -> list[Finding]:
    raw = path.read_text(encoding="utf-8")
    statements = split_statements(raw)
    findings: list[Finding] = []

    codes = {"EC001", "EC002", "EC003", "EC004"}
    recreated = {_bare(match.group(1)) for match in _RECREATE.finditer(normalize(raw))}

    for statement in statements:
        text = normalize(statement.text)
        for code, pattern in _PATTERNS:
            match = pattern.search(text)
            if not match:
                continue
            if code == "EC006":
                # A drop-and-recreate in one file is invisible to a client: the
                # transaction commits both halves together. Only a drop whose
                # replacement is missing (or lives elsewhere) is a break.
                target = _DROP_OBJECT.search(text)
                if target and _bare(target.group(1)) in recreated:
                    continue
            findings.append(
                Finding(
                    version=path.stem.split("_")[0],
                    filename=path.name,
                    line=statement.line,
                    code=code,
                    statement=_clip(statement.text),
                )
            )
    return findings


def _bare(token: str) -> str:
    return token.strip().strip('"').split("(")[0].strip()


def _clip(text: str, limit: int = 110) -> str:
    collapsed = re.sub(r"\s+", " ", text).strip()
    return collapsed if len(collapsed) <= limit else collapsed[: limit - 1] + "…"


def load_baseline(path: Path) -> dict[tuple[str, str], tuple[int, str]]:
    """Read `<version> <code> <count> [reason]` lines.

    The count matters: a migration that already had one accepted `drop column`
    must not get a second one for free just because its version is listed.
    """
    entries: dict[tuple[str, str], tuple[int, str]] = {}
    if not path.exists():
        return entries
    for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        parts = stripped.split(None, 3)
        if (
            len(parts) < 3
            or not re.fullmatch(r"\d{14}", parts[0])
            or not re.fullmatch(r"EC\d{3}", parts[1])
            or not parts[2].isdigit()
            or int(parts[2]) < 1
        ):
            raise ValueError(f"{path.name}:{number}: expected '<14-digit version> <ECnnn> <count> [reason]'")
        entries[(parts[0], parts[1])] = (int(parts[2]), parts[3] if len(parts) > 3 else "")
    return entries


def _contract_findings(path: Path, findings: list[Finding]) -> tuple[list[tuple[str, str]], bool, bool]:
    """Check the declarations a migration owes for what it removes.

    Returns (problems, contract_allowed, backfill_allowed). A declaration that
    is present and specific enough turns the finding it covers into a reviewed
    contract step; a missing or thin one leaves it a violation.
    """
    if not findings:
        return [], False, False
    raw = path.read_text(encoding="utf-8")
    problems: list[tuple[str, str]] = []
    by_code: dict[str, list[Finding]] = {}
    for finding in findings:
        by_code.setdefault(finding.code, []).append(finding)

    contract = _markers(raw, _CONTRACT_MARKER)
    backfill = _markers(raw, _BACKFILL_MARKER)

    contract_codes = {"EC001", "EC002", "EC003", "EC005", "EC006"}
    contracted = bool(contract_codes & set(by_code))
    contract_allowed = False
    if contracted:
        if not contract:
            codes = ", ".join(sorted(contract_codes & set(by_code)))
            problems.append(
                (
                    "missing-contract-marker",
                    f"{path.name}: {codes} without `-- pd-contract: <expand-version> <reason>`",
                )
            )
        else:
            contract_allowed = True
        for match in contract:
            reason = match.group("reason").strip()
            if len(reason.split()) < 3:
                contract_allowed = False
                problems.append(
                    (
                        "thin-contract-reason",
                        f"{path.name}: pd-contract reason is too short to audit — say what replaced it",
                    )
                )

    backfill_allowed = False
    if "EC004" in by_code:
        if not backfill:
            problems.append(
                (
                    "missing-backfill-marker",
                    f"{path.name}: set not null without `-- pd-backfill: <how every existing row was filled>`",
                )
            )
        else:
            backfill_allowed = True
    for match in backfill:
        if len(match.group("reason").strip().split()) < 3:
            backfill_allowed = False
            problems.append(
                (
                    "thin-backfill-reason",
                    f"{path.name}: pd-backfill reason is too short to audit — say how the rows were filled",
                )
            )
    return problems, contract_allowed, backfill_allowed


def check(migrations_dir: Path = DEFAULT_MIGRATIONS, baseline_path: Path | None = None) -> Result:
    baseline_path = baseline_path or migrations_dir / BASELINE_NAME
    baseline = load_baseline(baseline_path)
    result = Result()
    used: set[tuple[str, str]] = set()

    files = sorted(p for p in migrations_dir.glob("*.sql") if re.match(r"\d{14}_", p.name))
    by_version = {p.stem.split("_")[0]: p for p in files}

    for path in files:
        findings = analyze_file(path)
        result.findings.extend(findings)

        # Grandfather only as many occurrences as the baseline admits, in file
        # order, so a second drop in a listed migration is still a violation.
        remaining: dict[tuple[str, str], int] = {}
        for finding in findings:
            pair = (finding.version, finding.code)
            if pair not in baseline:
                continue
            budget = remaining.setdefault(pair, baseline[pair][0])
            if budget > 0:
                finding.grandfathered = True
                remaining[pair] = budget - 1
                used.add(pair)

        # Only an unexcused finding needs a declaration. The historical entries
        # were reviewed as a release, not annotated retroactively.
        open_findings = [f for f in findings if not f.grandfathered]
        problems, contract_allowed, backfill_allowed = _contract_findings(path, open_findings)
        result.missing_markers.extend(problems)
        for finding in open_findings:
            if finding.code == "EC004" and backfill_allowed:
                finding.declared = True
            elif finding.code != "EC004" and contract_allowed:
                finding.declared = True

    # A contract marker must name an expansion that exists and came first. A
    # typo here would otherwise read as compliance while pointing at nothing.
    for path in files:
        version = path.stem.split("_")[0]
        for match in _markers(path.read_text(encoding="utf-8"), _CONTRACT_MARKER):
            target = by_version.get(match.group("version"))
            if target is None:
                result.missing_markers.append(
                    ("unknown-expand-version", f"{path.name}: pd-contract names {match.group('version')}, which is not a migration")
                )
            elif match.group("version") >= version:
                result.missing_markers.append(
                    ("non-preceding-expand", f"{path.name}: pd-contract names {match.group('version')}, which does not precede it")
                )

    result.stale_baseline = sorted(f"{version} {code}" for (version, code) in baseline.keys() - used)
    return result


def render_report(result: Result) -> str:
    lines: list[str] = []
    counts: dict[str, int] = {}
    for finding in result.findings:
        counts[finding.code] = counts.get(finding.code, 0) + 1
    lines.append(f"expand-and-contract: {len(result.findings)} historical finding(s), "
                 f"{len(result.grandfathers)} grandfathered, {len(result.contracts)} declared contract step(s), "
                 f"{len(result.violations)} in violation")
    for code in sorted(counts):
        rule = _RULE_BY_CODE[code]
        lines.append(f"  {code}  {rule.title:<28} {counts[code]:>3}  ({rule.marker})")

    if result.violations:
        lines.append("")
        lines.append("violations:")
        for finding in result.violations:
            rule = _RULE_BY_CODE[finding.code]
            lines.append(f"  {finding.filename}:{finding.line}: {finding.code} {rule.title}")
            lines.append(f"      {finding.statement}")
            lines.append(f"      fix: {rule.guidance}")
    if result.missing_markers:
        lines.append("")
        lines.append("declarations:")
        for problem, detail in result.missing_markers:
            lines.append(f"  {problem}: {detail}")
    if result.stale_baseline:
        lines.append("")
        lines.append("stale baseline entries (the finding they excused is gone):")
        for entry in result.stale_baseline:
            lines.append(f"  {entry}")
    if result.ok:
        lines.append("")
        lines.append("POLICY: PASS — no undeclared break in the migration chain")
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Expand-and-contract policy for Phone Diary migrations.")
    parser.add_argument("--migrations", type=Path, default=DEFAULT_MIGRATIONS)
    parser.add_argument("--baseline", type=Path, default=None)
    parser.add_argument("--check", action="store_true", help="exit 1 on any violation (default when no action is given)")
    parser.add_argument("--report", action="store_true", help="print the full inventory")
    parser.add_argument("--json", action="store_true", help="print findings as JSON")
    parser.add_argument("--allow-stale", action="store_true", help="ignore baseline entries with no finding")
    args = parser.parse_args(argv)

    try:
        result = check(args.migrations, args.baseline)
    except (OSError, ValueError) as error:
        print(f"policy: {error}", file=sys.stderr)
        return 2

    if args.allow_stale:
        result.stale_baseline = []

    if args.json:
        print(
            json.dumps(
                {
                    "ok": result.ok,
                    "findings": [
                        {
                            "version": finding.version,
                            "file": finding.filename,
                            "line": finding.line,
                            "code": finding.code,
                            "statement": finding.statement,
                            "grandfathered": finding.grandfathered,
                        }
                        for finding in result.findings
                    ],
                    "declarations": [{"problem": problem, "detail": detail} for problem, detail in result.missing_markers],
                    "stale_baseline": result.stale_baseline,
                },
                indent=2,
            )
        )
    elif args.report or not args.check:
        print(render_report(result))

    if not result.ok:
        return 1
    if args.check or args.report:
        print("POLICY: PASS")
    return 0


if __name__ == "__main__":
    sys.exit(main())
