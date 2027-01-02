#!/usr/bin/env python3
"""Fail-closed SARIF alert-threshold gate for path-filtered CodeQL runs.

Verifies two invariants for every touched CodeQL language in a workflow run:
1. Local SARIF integrity: ``--sarif-dir`` exists and contains at least one
   valid, parseable ``*.sarif`` file.
2. Zero open security or quality findings for the analyzed category:
   - In CI mode (``--repo`` set), waits for the uploaded ``--sarif-id`` to reach
     ``processing_status == "complete"`` (when provided) and queries GitHub Code
     Scanning ``/code-scanning/alerts?state=open&ref=<ref>`` filtered to
     ``--category``. This uses GitHub's authoritative diffing, fingerprinting,
     and dismissal state for the touched language without tripping over
     untouched categories.
   - In offline mode (no ``--repo``), evaluates the local SARIF findings
     directly (honoring accepted SARIF suppressions and optional
     ``--dismissed-json`` / ``--open-alerts-json`` fixtures).
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import json
import os
from pathlib import Path
import re
import sys
import time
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
    fingerprint: str = ""


@dataclass(frozen=True)
class DismissedAlert:
    rule_id: str
    path: str
    start_line: int
    message: str
    number: int | None = None
    fingerprint: str = ""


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

            partial = result.get("partialFingerprints")
            fingerprint = ""
            if isinstance(partial, dict):
                fingerprint = str(partial.get("primaryLocationLineHash") or "")
            findings.append(
                SarifFinding(
                    rule_id=rule_id,
                    level=level,
                    path=artifact_path,
                    start_line=start_line,
                    message=message,
                    fingerprint=fingerprint,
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


def parse_open_alerts(
    raw_alerts: list[dict], category: str | None = None
) -> list[SarifFinding]:
    findings: list[SarifFinding] = []
    for item in raw_alerts:
        if not isinstance(item, dict):
            continue
        if item.get("state") not in (None, "open"):
            continue
        instance = item.get("most_recent_instance") or {}
        if category and instance.get("category") != category:
            continue
        rule = item.get("rule") or {}
        rule_id = str(rule.get("id") or "unknown-rule")
        level = str(rule.get("security_severity_level") or rule.get("severity") or "warning")
        location = instance.get("location") or {}
        path = normalize_path(str(location.get("path") or ""))
        raw_line = location.get("start_line")
        start_line = raw_line if isinstance(raw_line, int) and raw_line >= 1 else 1
        message_obj = instance.get("message") or {}
        message = str(message_obj.get("text") or rule.get("description") or "")
        findings.append(
            SarifFinding(
                rule_id=rule_id,
                level=level,
                path=path,
                start_line=start_line,
                message=message,
            )
        )
    return findings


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
        fingerprint = str(instance.get("fingerprint") or item.get("fingerprint") or "")
        if rule_id:
            dismissed.append(
                DismissedAlert(
                    rule_id=rule_id,
                    path=path,
                    start_line=start_line,
                    message=message,
                    number=number,
                    fingerprint=fingerprint,
                )
            )
    return dismissed


_NEXT_LINK_RE = re.compile(r'<([^>]+)>;\s*rel="next"')


def _github_get_json(url: str, token: str) -> tuple[object, str]:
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
            return payload, link_header
    except (urllib.error.URLError, TimeoutError, json.JSONDecodeError) as exc:
        raise ValueError(f"GitHub API request failed for {url}: {exc}") from exc


def wait_for_sarif_processing(
    repo: str,
    sarif_id: str,
    token: str,
    api_base: str = "https://api.github.com",
    timeout_seconds: int = 120,
    poll_interval: float = 3.0,
) -> None:
    if not token:
        raise ValueError("GITHUB_TOKEN is required to check SARIF processing status")
    url = f"{api_base.rstrip('/')}/repos/{repo}/code-scanning/sarifs/{urllib.parse.quote(sarif_id, safe='')}"
    deadline = time.monotonic() + timeout_seconds
    while True:
        payload, _ = _github_get_json(url, token)
        if not isinstance(payload, dict):
            raise ValueError(f"unexpected sarif status payload type: {type(payload).__name__}")
        status = str(payload.get("processing_status") or "")
        if status == "complete":
            return
        if status == "failed":
            errors = payload.get("errors") or []
            raise ValueError(f"SARIF processing failed for {sarif_id}: {errors}")
        if time.monotonic() >= deadline:
            raise ValueError(f"timed out waiting for SARIF {sarif_id} processing (last status={status!r})")
        time.sleep(poll_interval)


def fetch_open_alerts(
    repo: str,
    ref: str,
    token: str,
    api_base: str = "https://api.github.com",
    category: str | None = None,
) -> list[SarifFinding]:
    if not token:
        raise ValueError("GITHUB_TOKEN is required to query open CodeQL alerts")
    query = urllib.parse.urlencode(
        {"state": "open", "ref": ref, "tool_name": "CodeQL", "per_page": "100"}
    )
    url: str | None = f"{api_base.rstrip('/')}/repos/{repo}/code-scanning/alerts?{query}"
    raw_alerts: list[dict] = []

    while url:
        payload, link_header = _github_get_json(url, token)
        if not isinstance(payload, list):
            raise ValueError(f"unexpected code-scanning alerts payload type: {type(payload).__name__}")
        raw_alerts.extend(item for item in payload if isinstance(item, dict))
        match = _NEXT_LINK_RE.search(link_header)
        url = match.group(1) if match else None

    return parse_open_alerts(raw_alerts, category=category)


def _dismissal_identity_matches(finding: SarifFinding, alert: DismissedAlert) -> bool:
    if alert.rule_id != finding.rule_id or alert.path != finding.path:
        return False
    if finding.fingerprint and alert.fingerprint:
        return finding.fingerprint == alert.fingerprint
    norm_finding = normalize_message(finding.message)
    norm_alert = normalize_message(alert.message)
    return bool(norm_finding and norm_alert and norm_finding == norm_alert)


def filter_undismissed_findings(
    findings: list[SarifFinding], dismissed: list[DismissedAlert]
) -> tuple[list[SarifFinding], int]:
    """Return ``(undismissed_findings, matched_dismissed_count)`` for offline SARIF checks.

    Requires stable identity agreement (matching SARIF fingerprint when present
    on both sides, otherwise identical non-empty message text) so replacing a
    dismissed finding with a different finding on the same line still fails
    closed.
    """
    available = list(range(len(dismissed)))
    unmatched_after_pass1: list[SarifFinding] = []
    matched = 0

    for finding in findings:
        hit_idx: int | None = None
        for idx in available:
            alert = dismissed[idx]
            if alert.start_line == finding.start_line and _dismissal_identity_matches(finding, alert):
                hit_idx = idx
                break
        if hit_idx is not None:
            available.remove(hit_idx)
            matched += 1
        else:
            unmatched_after_pass1.append(finding)

    undismissed: list[SarifFinding] = []
    for finding in unmatched_after_pass1:
        hit_idx = None
        for idx in available:
            alert = dismissed[idx]
            if _dismissal_identity_matches(finding, alert):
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
    parser.add_argument("--repo", help="GitHub repository (owner/name) for querying open CodeQL alerts")
    parser.add_argument("--ref", default="refs/heads/master", help="Git ref to inspect for open CodeQL alerts")
    parser.add_argument("--sarif-id", help="Uploaded SARIF ID from github/codeql-action/analyze")
    parser.add_argument("--category", help="Optional CodeQL SARIF category filter (e.g. /language:python)")
    parser.add_argument("--open-alerts-json", type=Path, help="Local JSON file of open alerts (offline/testing)")
    parser.add_argument("--dismissed-json", type=Path, help="Local JSON file of dismissed alerts (offline/testing)")
    args = parser.parse_args(argv)

    try:
        sarif_files, local_findings = load_sarif_dir(args.sarif_dir)
    except ValueError as exc:
        print(f"::error::CodeQL SARIF gate blocked: {exc}", file=sys.stderr)
        return 1

    try:
        if args.open_alerts_json is not None:
            raw = json.loads(args.open_alerts_json.read_text(encoding="utf-8"))
            if not isinstance(raw, list):
                raise ValueError("--open-alerts-json must contain a JSON array")
            failing = parse_open_alerts(raw, category=args.category)
            mode = "api-fixture"
        elif args.repo:
            token = os.environ.get("GITHUB_TOKEN", "")
            api_base = os.environ.get("GITHUB_API_URL", "https://api.github.com")
            if args.sarif_id:
                wait_for_sarif_processing(
                    repo=args.repo,
                    sarif_id=args.sarif_id,
                    token=token,
                    api_base=api_base,
                )
            failing = fetch_open_alerts(
                repo=args.repo,
                ref=args.ref,
                token=token,
                api_base=api_base,
                category=args.category,
            )
            mode = f"github-code-scanning({args.ref})"
        else:
            dismissed: list[DismissedAlert] = []
            if args.dismissed_json is not None:
                raw = json.loads(args.dismissed_json.read_text(encoding="utf-8"))
                if not isinstance(raw, list):
                    raise ValueError("--dismissed-json must contain a JSON array")
                dismissed = parse_dismissed_alerts(raw, category=args.category)
            failing, _ = filter_undismissed_findings(local_findings, dismissed)
            mode = "local-sarif"
    except (OSError, json.JSONDecodeError, ValueError) as exc:
        print(f"::error::CodeQL SARIF gate blocked: {exc}", file=sys.stderr)
        return 1

    if failing:
        for finding in failing:
            print(format_annotation(finding), file=sys.stderr)
        print(
            f"::error::CodeQL SARIF gate failed ({mode}): {len(failing)} open finding(s) "
            f"(sarif_files={len(sarif_files)}, category={args.category or 'all'})",
            file=sys.stderr,
        )
        return 1

    print(
        f"CodeQL SARIF gate: PASS ({mode}, sarif_files={len(sarif_files)}, "
        f"category={args.category or 'all'}, open_findings=0)"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
