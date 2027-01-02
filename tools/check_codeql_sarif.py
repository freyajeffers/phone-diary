#!/usr/bin/env python3
"""Fail-closed SARIF alert-threshold gate for path-filtered CodeQL runs.

Reads every ``*.sarif`` file written by ``github/codeql-action/analyze`` under
``--sarif-dir`` and fails if any security or quality finding is present that has
not been suppressed in SARIF or dismissed on the base branch in GitHub Code
Scanning.
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import json
import os
from pathlib import Path
import re
import sys
import urllib.error
import urllib.parse
import urllib.request


@dataclass(frozen=True)
class SarifFinding:
    rule_id: str
    level: str
    path: str
    start_line: int
    message: str


@dataclass(frozen=True)
class DismissedAlert:
    rule_id: str
    path: str
    start_line: int
    message: str
    number: int | None = None


def normalize_path(raw: str) -> str:
    value = (raw or "").strip().replace("\\", "/")
    if value.startswith("file://"):
        value = value[len("file://") :]
    while value.startswith("./"):
        value = value[2:]
    return value.lstrip("/")


def normalize_message(raw: str) -> str:
    return " ".join((raw or "").split())


def is_sarif_suppressed(result: dict) -> bool:
    suppressions = result.get("suppressions")
    if not isinstance(suppressions, list):
        return False
    for entry in suppressions:
        if not isinstance(entry, dict):
            continue
        status = entry.get("status")
        if status is None or status == "accepted":
            return True
    return False


def _rule_default_levels(run: dict) -> dict[str, str]:
    levels: dict[str, str] = {}
    tool = run.get("tool") or {}
    components = [tool.get("driver") or {}]
    extensions = tool.get("extensions")
    if isinstance(extensions, list):
        components.extend(ext for ext in extensions if isinstance(ext, dict))
    for component in components:
        rules = component.get("rules")
        if not isinstance(rules, list):
            continue
        for rule in rules:
            if not isinstance(rule, dict):
                continue
            rule_id = rule.get("id")
            default_cfg = rule.get("defaultConfiguration") or {}
            level = default_cfg.get("level")
            if isinstance(rule_id, str) and isinstance(level, str):
                levels[rule_id] = level
    return levels


def parse_sarif_file(path: Path) -> list[SarifFinding]:
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise ValueError(f"failed to parse SARIF file {path}: {exc}") from exc

    runs = data.get("runs")
    if not isinstance(runs, list):
        raise ValueError(f"SARIF file {path} is missing a 'runs' array")

    findings: list[SarifFinding] = []
    for run in runs:
        if not isinstance(run, dict):
            continue
        rule_levels = _rule_default_levels(run)
        results = run.get("results") or []
        if not isinstance(results, list):
            continue
        for result in results:
            if not isinstance(result, dict):
                continue
            if is_sarif_suppressed(result):
                continue
            rule_id = str(result.get("ruleId") or "unknown-rule")
            level = str(result.get("level") or rule_levels.get(rule_id) or "warning")
            message_obj = result.get("message") or {}
            message = str(message_obj.get("text") or message_obj.get("markdown") or "")

            artifact_path = ""
            start_line = 1
            locations = result.get("locations")
            if isinstance(locations, list) and locations:
                first_loc = locations[0] if isinstance(locations[0], dict) else {}
                phys = first_loc.get("physicalLocation") or {}
                artifact = phys.get("artifactLocation") or {}
                artifact_path = normalize_path(str(artifact.get("uri") or ""))
                region = phys.get("region") or {}
                raw_line = region.get("startLine")
                if isinstance(raw_line, int) and raw_line >= 1:
                    start_line = raw_line

            findings.append(
                SarifFinding(
                    rule_id=rule_id,
                    level=level,
                    path=artifact_path,
                    start_line=start_line,
                    message=message,
                )
            )
    return findings


def load_sarif_dir(sarif_dir: Path) -> tuple[list[Path], list[SarifFinding]]:
    if not sarif_dir.is_dir():
        raise ValueError(f"SARIF directory does not exist: {sarif_dir}")
    sarif_files = sorted(sarif_dir.rglob("*.sarif"))
    if not sarif_files:
        raise ValueError(f"no .sarif files found under {sarif_dir}")
    findings: list[SarifFinding] = []
    for sarif_file in sarif_files:
        findings.extend(parse_sarif_file(sarif_file))
    return sarif_files, findings


def parse_dismissed_alerts(
    raw_alerts: list[dict], category: str | None = None
) -> list[DismissedAlert]:
    dismissed: list[DismissedAlert] = []
    for item in raw_alerts:
        if not isinstance(item, dict):
            continue
        if item.get("state") not in (None, "dismissed"):
            continue
        instance = item.get("most_recent_instance") or {}
        if category and instance.get("category") not in (None, category):
            continue
        rule = item.get("rule") or {}
        rule_id = str(rule.get("id") or "")
        location = instance.get("location") or {}
        path = normalize_path(str(location.get("path") or ""))
        raw_line = location.get("start_line")
        start_line = raw_line if isinstance(raw_line, int) and raw_line >= 1 else 1
        message_obj = instance.get("message") or {}
        message = str(message_obj.get("text") or "")
        number = item.get("number") if isinstance(item.get("number"), int) else None
        if rule_id:
            dismissed.append(
                DismissedAlert(
                    rule_id=rule_id,
                    path=path,
                    start_line=start_line,
                    message=message,
                    number=number,
                )
            )
    return dismissed


_NEXT_LINK_RE = re.compile(r'<([^>]+)>;\s*rel="next"')


def fetch_dismissed_alerts(
    repo: str,
    ref: str,
    token: str,
    api_base: str = "https://api.github.com",
    category: str | None = None,
) -> list[DismissedAlert]:
    if not token:
        raise ValueError("GITHUB_TOKEN is required to query dismissed CodeQL alerts")
    query = urllib.parse.urlencode(
        {"state": "dismissed", "ref": ref, "per_page": "100"}
    )
    url: str | None = f"{api_base.rstrip('/')}/repos/{repo}/code-scanning/alerts?{query}"
    raw_alerts: list[dict] = []

    while url:
        req = urllib.request.Request(
            url,
            headers={
                "Accept": "application/vnd.github+json",
                "Authorization": f"Bearer {token}",
                "X-GitHub-Api-Version": "2022-11-28",
                "User-Agent": "phone-diary-codeql-sarif-gate",
            },
        )
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                payload = json.loads(resp.read().decode("utf-8"))
                link_header = resp.headers.get("Link") or ""
        except (urllib.error.URLError, TimeoutError, json.JSONDecodeError) as exc:
            raise ValueError(f"failed to fetch dismissed CodeQL alerts from {url}: {exc}") from exc

        if not isinstance(payload, list):
            raise ValueError(f"unexpected code-scanning alerts payload type: {type(payload).__name__}")
        raw_alerts.extend(item for item in payload if isinstance(item, dict))

        match = _NEXT_LINK_RE.search(link_header)
        url = match.group(1) if match else None

    return parse_dismissed_alerts(raw_alerts, category=category)


def filter_undismissed_findings(
    findings: list[SarifFinding], dismissed: list[DismissedAlert]
) -> tuple[list[SarifFinding], int]:
    """Return ``(undismissed_findings, matched_dismissed_count)``.

    Uses two-pass 1-for-1 multiset matching so pre-existing dismissed alerts on
    the base branch do not fail CI, even across pure line-number shifts, while
    any additional finding in the same file still fails closed.
    """
    available = list(range(len(dismissed)))
    unmatched_after_pass1: list[SarifFinding] = []
    matched = 0

    # Pass 1: exact (rule_id, path, start_line) match.
    for finding in findings:
        hit_idx: int | None = None
        for idx in available:
            alert = dismissed[idx]
            if (
                alert.rule_id == finding.rule_id
                and alert.path == finding.path
                and alert.start_line == finding.start_line
            ):
                hit_idx = idx
                break
        if hit_idx is not None:
            available.remove(hit_idx)
            matched += 1
        else:
            unmatched_after_pass1.append(finding)

    # Pass 2: line-shifted fallback matching exact (rule_id, path, message).
    undismissed: list[SarifFinding] = []
    for finding in unmatched_after_pass1:
        norm_msg = normalize_message(finding.message)
        hit_idx = None
        if norm_msg:
            for idx in available:
                alert = dismissed[idx]
                if (
                    alert.rule_id == finding.rule_id
                    and alert.path == finding.path
                    and normalize_message(alert.message) == norm_msg
                ):
                    hit_idx = idx
                    break
        if hit_idx is not None:
            available.remove(hit_idx)
            matched += 1
        else:
            undismissed.append(finding)

    return undismissed, matched


def format_annotation(finding: SarifFinding) -> str:
    msg = normalize_message(finding.message) or "CodeQL alert detected"
    if finding.path:
        return (
            f"::error file={finding.path},line={finding.start_line},"
            f"title=CodeQL ({finding.rule_id})::[{finding.level}] {msg}"
        )
    return f"::error title=CodeQL ({finding.rule_id})::[{finding.level}] {msg}"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sarif-dir", required=True, type=Path, help="Directory containing CodeQL .sarif output")
    parser.add_argument("--repo", help="GitHub repository (owner/name) for fetching dismissed base-branch alerts")
    parser.add_argument("--ref", default="refs/heads/master", help="Base ref for dismissed alerts lookup")
    parser.add_argument("--category", help="Optional CodeQL SARIF category filter (e.g. /language:python)")
    parser.add_argument("--dismissed-json", type=Path, help="Local JSON file of dismissed alerts (offline/testing)")
    args = parser.parse_args(argv)

    try:
        sarif_files, findings = load_sarif_dir(args.sarif_dir)
    except ValueError as exc:
        print(f"::error::CodeQL SARIF gate blocked: {exc}", file=sys.stderr)
        return 1

    dismissed: list[DismissedAlert] = []
    try:
        if args.dismissed_json is not None:
            raw = json.loads(args.dismissed_json.read_text(encoding="utf-8"))
            if not isinstance(raw, list):
                raise ValueError("--dismissed-json must contain a JSON array")
            dismissed = parse_dismissed_alerts(raw, category=args.category)
        elif args.repo:
            token = os.environ.get("GITHUB_TOKEN", "")
            api_base = os.environ.get("GITHUB_API_URL", "https://api.github.com")
            dismissed = fetch_dismissed_alerts(
                repo=args.repo,
                ref=args.ref,
                token=token,
                api_base=api_base,
                category=args.category,
            )
    except (OSError, json.JSONDecodeError, ValueError) as exc:
        print(f"::error::CodeQL SARIF gate blocked: {exc}", file=sys.stderr)
        return 1

    undismissed, matched_dismissed = filter_undismissed_findings(findings, dismissed)
    if undismissed:
        for finding in undismissed:
            print(format_annotation(finding), file=sys.stderr)
        print(
            f"::error::CodeQL SARIF gate failed: {len(undismissed)} undismissed finding(s) "
            f"(files={len(sarif_files)}, total={len(findings)}, dismissed={matched_dismissed})",
            file=sys.stderr,
        )
        return 1

    print(
        f"CodeQL SARIF gate: PASS (files={len(sarif_files)}, total={len(findings)}, "
        f"dismissed={matched_dismissed}, undismissed=0)"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
