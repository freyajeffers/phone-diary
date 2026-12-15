#!/usr/bin/env python3
"""The v1.0.0 public-launch Go/No-Go checklist (W14-01 §4), executable.

Every row of the checklist is one of three things, and the verdict only ever counts a
verdict:

  * a command this script runs and reads the exit code of (the technical suites, the
    accessibility and PII gates, the DPC manifest gate, the full-lifecycle scenario);
  * a measurement it asks `tools/launch/sla.py` for (the six quantitative SLAs);
  * an evidence record it reads from `docs/release/evidence-ledger.json` for the things
    that cannot be executed on a build host — a 48-hour battery soak, three physical
    OEMs, a quarterly restore drill, a legal sign-off.

A missing evidence record is NOT_RUN, and a NOT_RUN is a blocker exactly like a FAIL. A
checklist that treats "nobody checked" as "fine" is the one failure mode a launch gate
exists to prevent. The verdict is GO only when all 16 blocking rows are PASS.

Usage:
    python3 tools/launch/checklist.py verify-definition
    python3 tools/launch/checklist.py run --base http://127.0.0.1:8092 \\
        --json evidence.json --markdown summary.md
    python3 tools/launch/checklist.py run --exclude TECH-SUITES   # record what did not run
"""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
import time
from dataclasses import asdict, dataclass
from datetime import date, datetime, timezone
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import evidence as ev  # noqa: E402
import sla as sla_mod  # noqa: E402

ROOT = HERE.parents[1]
PASS, FAIL, NOT_RUN = "PASS", "FAIL", "NOT_RUN"
GROUPS = ("technical", "sla", "lifecycle", "hardware", "ops-legal")

# The plan's four checklist bullets, kept beside the rows so `verify-definition` can
# fail when a row is dropped or renamed out of the checklist.
PLAN_COVERAGE = {
    "release-gate exits 0 (reproducible parity, zero undocumented permissions, Android/pgTAP/Portal/Edge suites)": (
        "TECH-SUITES",
        "TECH-FUNCTIONS",
        "TECH-DPC",
    ),
    "verify-dpc-manifest.sh passes": ("TECH-DPC",),
    "WCAG 2.2 AA and PII log linter pass": ("TECH-WCAG", "TECH-PII"),
    "full-lifecycle cross-phase integration scenario": ("CYCLE",),
    "battery, bandwidth, storage and latency SLAs validated": (
        "SLA-BATTERY",
        "SLA-BANDWIDTH",
        "SLA-PUSH",
        "SLA-PORTAL",
        "SLA-STORAGE",
        "SLA-SEARCH",
    ),
    "HIL passes across >=3 physical OEMs (Pixel, Samsung, Motorola) + Waydroid": ("HW-HIL",),
    "48-hour beta soak completes with zero crashes": ("HW-SOAK",),
    "quarterly encrypted backup restore drill (<30 min RTO, intact audit hash chain)": ("OPS-DR",),
    "external US-California COPPA/CCPA legal sign-off (WP-D4) recorded": ("LEGAL-WPD4",),
}

# sla.py row key (in its JSON report) for each SLA checklist row.
SLA_KEYS = {
    "SLA-BATTERY": "battery",
    "SLA-BANDWIDTH": "bandwidth",
    "SLA-PUSH": "push_latency",
    "SLA-PORTAL": "portal_ssr",
    "SLA-STORAGE": "storage",
    "SLA-SEARCH": "search",
}


@dataclass(frozen=True)
class Row:
    id: str
    group: str
    title: str
    requirement: str
    kind: str  # command | sla | lifecycle | evidence
    command: tuple[str, ...] = ()
    cwd: str = ""
    timeout: int = 3600
    evidence_gate: str = ""
    validator: str = ""


def rows() -> list[Row]:
    return [
        Row(
            "TECH-SUITES",
            "technical",
            "Local CI mirror: Android, pgTAP, portal, a11y, i18n, licence, red-team, witnessing, plumbing, reproducible build",
            "tools/check-ci.sh exits 0",
            "command",
            command=("./tools/check-ci.sh",),
            timeout=10800,
        ),
        Row(
            "TECH-FUNCTIONS",
            "technical",
            "Edge Functions: contract, envelope, push copy, SSRF, delivery, auth",
            "tools/test-functions.sh exits 0 — no CDN imports, web-push known-answer",
            "command",
            command=("bash", "tools/test-functions.sh"),
            timeout=900,
        ),
        Row(
            "TECH-DPC",
            "technical",
            "Compiled manifest gate DPC-01..DPC-09",
            "tools/verify-dpc-manifest.sh passes on the built APK",
            "command",
            command=(
                "bash",
                "tools/verify-dpc-manifest.sh",
                "--allow-debug",
                "--apk",
                "android/app/build/outputs/apk/debug/app-debug.apk",
            ),
            timeout=300,
        ),
        Row(
            "TECH-WCAG",
            "technical",
            "WCAG 2.2 AA: axe-core and Pa11y over every rendered page",
            "no axe or Pa11y violation at the pinned WCAG tags",
            "command",
            command=("node", "--test", "test/a11y/axe.test.mjs", "test/a11y/pa11y.test.mjs"),
            cwd="portal",
            timeout=900,
        ),
        Row(
            "TECH-PII",
            "technical",
            "PII log linter: allow-listed fields, redaction, content-free audit detail",
            "portal/test/pii-log-linter.test.mjs and observability.test.mjs pass",
            "command",
            command=("node", "--test", "test/pii-log-linter.test.mjs", "test/observability.test.mjs"),
            cwd="portal",
            timeout=300,
        ),
        Row(
            "CYCLE",
            "lifecycle",
            "Full-lifecycle cross-phase integration scenario (W14-01 §3)",
            "tools/launch/lifecycle.py reports zero failed steps (handset steps are SKIP_DEVICE)",
            "lifecycle",
        ),
        Row(
            "SLA-BATTERY",
            "sla",
            "Android daily battery overhead",
            "< 2.0% total daily drain (48 h handset soak, Device Owner and non-DO)",
            "sla",
        ),
        Row(
            "SLA-BANDWIDTH",
            "sla",
            "Prepaid cellular bandwidth",
            "< 15 MB/month control plane; 0 MB background APK downloads on metered networks",
            "sla",
        ),
        Row(
            "SLA-PUSH",
            "sla",
            "UnifiedPush command latency",
            "< 5.0 s p95 parent pause/bonus to handset enforcement",
            "sla",
        ),
        Row(
            "SLA-PORTAL",
            "sla",
            "Zero-JS Hono portal SSR",
            "< 200 ms p95 SSR; zero inline JS; no page needs JS",
            "sla",
        ),
        Row(
            "SLA-STORAGE",
            "sla",
            "Supabase 500 MB free tier",
            "< 500 bytes/device/day daily summaries; < 75% steady-state DB utilisation",
            "sla",
        ),
        Row(
            "SLA-SEARCH",
            "sla",
            "Local Ollama semantic search",
            "< 250 ms p95 hybrid; MRR@5 >= 0.85; Hit@1 >= 0.75",
            "sla",
        ),
        Row(
            "HW-HIL",
            "hardware",
            "HIL bench across physical OEMs and Waydroid",
            "tools/test-device-owner-hil.sh passes on >= 3 physical OEMs (Pixel, Samsung, Motorola) plus Waydroid",
            "evidence",
            evidence_gate="HW-HIL",
            validator="hw_hil",
        ),
        Row(
            "HW-SOAK",
            "hardware",
            "48-hour beta soak",
            "48 hours of real use with zero crashes and zero ANRs",
            "evidence",
            evidence_gate="HW-SOAK",
            validator="hw_soak",
        ),
        Row(
            "OPS-DR",
            "ops-legal",
            "Quarterly encrypted backup restore drill",
            "restore completes in < 30 minutes with the audit hash chain intact",
            "evidence",
            evidence_gate="OPS-DR",
            validator="ops_dr",
        ),
        Row(
            "LEGAL-WPD4",
            "ops-legal",
            "External US-California COPPA/CCPA legal sign-off (WP-D4)",
            "a signed-off review is on record before public F-Droid promotion or Release 0.3 media",
            "evidence",
            evidence_gate="LEGAL-WPD4",
            validator="legal_wpd4",
        ),
    ]


# ---------------------------------------------------------------------------
# Evidence validators: each returns (status, measured, detail)
# ---------------------------------------------------------------------------


def hw_hil(record: ev.Record, today: date) -> tuple[str, str, str]:
    devices = record.metrics.get("devices", [])
    manufacturers = {
        str(d.get("manufacturer", "")).lower()
        for d in devices
        if isinstance(d, dict) and d.get("result") == "pass"
    }
    required = {"google", "samsung", "motorola"}
    waydroid = record.metrics.get("waydroid")
    waydroid_ok = isinstance(waydroid, dict) and waydroid.get("result") == "pass"
    ok = required <= manufacturers and waydroid_ok and all(
        isinstance(d, dict) and d.get("result") == "pass" for d in devices
    )
    measured = f"OEMs passed: {sorted(manufacturers)}; waydroid: {waydroid_ok}"
    detail = f"requires {sorted(required)} and Waydroid instrumentation; record: {record.summary}"
    return (PASS if ok else FAIL), measured, detail


def hw_soak(record: ev.Record, today: date) -> tuple[str, str, str]:
    hours = float(record.metrics.get("hours", 0))
    crashes = int(record.metrics.get("crashes", 1))
    anrs = int(record.metrics.get("anrs", 0))
    ok = hours >= 48 and crashes == 0 and anrs == 0
    measured = f"{hours:.0f} h, crashes {crashes}, ANRs {anrs}"
    return (PASS if ok else FAIL), measured, record.summary


def ops_dr(record: ev.Record, today: date) -> tuple[str, str, str]:
    rto = float(record.metrics.get("rto_minutes", 999))
    intact = record.metrics.get("audit_chain_intact") is True
    recorded = date.fromisoformat(record.recorded_at[:10])
    age = (today - recorded).days
    ok = rto < 30 and intact and age <= 92
    measured = f"RTO {rto:.0f} min, audit chain intact={intact}, record age {age} d"
    return (PASS if ok else FAIL), measured, record.summary


def legal_wpd4(record: ev.Record, today: date) -> tuple[str, str, str]:
    approved = record.metrics.get("signed_off") is True
    jurisdiction = str(record.metrics.get("jurisdiction", ""))
    ok = approved and "california" in jurisdiction.lower()
    measured = f"signed_off={approved}, jurisdiction={jurisdiction or '(none)'}"
    return (PASS if ok else FAIL), measured, record.summary


VALIDATORS = {
    "hw_hil": hw_hil,
    "hw_soak": hw_soak,
    "ops_dr": ops_dr,
    "legal_wpd4": legal_wpd4,
}


# ---------------------------------------------------------------------------
# Definition checks
# ---------------------------------------------------------------------------


def definition_problems(
    defined: list[Row] | None = None,
    ledger_path: Path = ev.DEFAULT_LEDGER,
    root: Path = ROOT,
) -> list[str]:
    """Problems with the checklist definition and its ledger (empty list is the happy path)."""

    problems: list[str] = []
    defined = rows() if defined is None else defined
    ids = [row.id for row in defined]
    if len(ids) != len(set(ids)):
        problems.append("duplicate checklist row id")
    known = set(ids)

    for row in defined:
        if row.group not in GROUPS:
            problems.append(f"{row.id}: unknown group {row.group!r}")
        if row.kind == "command":
            if not row.command:
                problems.append(f"{row.id}: command row has no command")
                continue
            target = (root / row.cwd) if row.cwd else root
            if not target.is_dir():
                problems.append(f"{row.id}: working directory does not exist: {target}")
            executable = row.command[0]
            if executable.startswith("./"):
                if not (root / executable).exists():
                    problems.append(f"{row.id}: command not found: {executable}")
            elif executable in ("bash", "node", "python3"):
                path = row.command[1] if len(row.command) > 1 else ""
                if path and not path.startswith("-") and not (root / path).exists():
                    problems.append(f"{row.id}: script not found: {path}")
            else:
                problems.append(f"{row.id}: unsupported command head {executable!r}")
        elif row.kind == "evidence":
            if not row.evidence_gate:
                problems.append(f"{row.id}: evidence row has no ledger gate")
            if row.validator not in VALIDATORS:
                problems.append(f"{row.id}: unknown evidence validator {row.validator!r}")
        elif row.kind == "sla":
            if row.id not in SLA_KEYS:
                problems.append(f"{row.id}: SLA row is not in the sla.py map")
        elif row.kind == "lifecycle":
            if not (root / "tools/launch/lifecycle.py").exists():
                problems.append(f"{row.id}: tools/launch/lifecycle.py is missing")

    for requirement, covering in PLAN_COVERAGE.items():
        for row_id in covering:
            if row_id not in known:
                problems.append(f"plan bullet '{requirement}' names missing row {row_id}")
    for row in defined:
        if not any(row.id in covering for covering in PLAN_COVERAGE.values()):
            problems.append(f"{row.id}: row is not named by any plan coverage bullet")

    # The six SLA rows must be the six sla.py reports.
    if set(SLA_KEYS) != {r.id for r in defined if r.kind == "sla"}:
        problems.append("SLA_KEYS and the sla-kind rows disagree")
    for key in SLA_KEYS.values():
        if key not in sla_mod.REPORT_KEYS:
            problems.append(f"sla.py does not report {key!r}")

    try:
        records = ev.load(ledger_path)
        problems.extend(f"evidence ledger: {p}" for p in ev.validate(records))
    except ev.EvidenceError as exc:
        problems.append(f"evidence ledger: {exc}")

    return problems


def verify_definition(ledger_path: Path = ev.DEFAULT_LEDGER) -> list[str]:
    return definition_problems(rows(), ledger_path)


def verdict_for(outcomes: list["Outcome"]) -> str:
    """GO only when there is at least one row and every row is PASS. NOT_RUN blocks."""

    if not outcomes:
        return "NO_GO"
    return "GO" if all(outcome.status == PASS for outcome in outcomes) else "NO_GO"


# ---------------------------------------------------------------------------
# Running
# ---------------------------------------------------------------------------


@dataclass
class Outcome:
    id: str
    group: str
    title: str
    requirement: str
    status: str
    measured: str
    detail: str
    command: str = ""
    artifact: str = ""
    duration_s: float = 0.0
    evidence: list[str] | None = None


def _tail(text: str, limit: int = 1200) -> str:
    text = text.strip()
    if len(text) <= limit:
        return text
    return "…" + text[-limit:]


def run_command(row: Row) -> Outcome:
    started = time.monotonic()
    cwd = (ROOT / row.cwd) if row.cwd else ROOT
    try:
        proc = subprocess.run(
            list(row.command),
            cwd=cwd,
            capture_output=True,
            text=True,
            timeout=row.timeout,
        )
        duration = time.monotonic() - started
        ok = proc.returncode == 0
        output = _tail((proc.stdout or "") + ("\n" + proc.stderr if proc.stderr else ""))
        return Outcome(
            row.id,
            row.group,
            row.title,
            row.requirement,
            PASS if ok else FAIL,
            f"exit {proc.returncode} in {duration:.1f}s",
            output,
            command=" ".join(row.command),
            duration_s=round(duration, 1),
        )
    except subprocess.TimeoutExpired as exc:
        duration = time.monotonic() - started
        return Outcome(
            row.id,
            row.group,
            row.title,
            row.requirement,
            FAIL,
            f"timed out after {row.timeout}s",
            _tail(str(exc.stdout or "") + "\n" + str(exc.stderr or "")),
            command=" ".join(row.command),
            duration_s=round(duration, 1),
        )
    except FileNotFoundError as exc:
        return Outcome(
            row.id,
            row.group,
            row.title,
            row.requirement,
            FAIL,
            f"could not execute: {exc}",
            "",
            command=" ".join(row.command),
        )


def evaluate_evidence(row: Row, records: list[ev.Record], today: date) -> Outcome:
    record = ev.latest(records, row.evidence_gate)
    if record is None:
        return Outcome(
            row.id,
            row.group,
            row.title,
            row.requirement,
            NOT_RUN,
            "no measured record in docs/release/evidence-ledger.json",
            "hardware/legal evidence cannot be produced on a build host; record the drill or "
            "sign-off in the ledger (tools/launch/evidence.py describes the shape).",
        )
    if record.status != "measured":
        return Outcome(
            row.id,
            row.group,
            row.title,
            row.requirement,
            NOT_RUN,
            f"newest ledger record is {record.status}",
            record.summary,
            evidence=record.evidence,
        )
    status, measured, detail = VALIDATORS[row.validator](record, today)
    return Outcome(
        row.id,
        row.group,
        row.title,
        row.requirement,
        status,
        measured,
        detail,
        evidence=record.evidence,
    )


def run_all(
    *,
    base: str,
    ledger_path: Path,
    excluded: set[str],
    portal_timeout: int = 10,
) -> dict:
    records = ev.load(ledger_path)
    today = datetime.now(timezone.utc).date()
    outcomes: list[Outcome] = []
    defined = rows()

    # The portal-backed rows run only when a local portal answers; otherwise they are
    # NOT_RUN with the reason, which is a blocker rather than a skip.
    portal_ready = False
    portal_reason = ""
    try:
        import urllib.request

        with urllib.request.urlopen(base.rstrip("/") + "/health/detail", timeout=portal_timeout) as resp:
            health = json.loads(resp.read().decode())
        if health.get("target") in ("127.0.0.1", "localhost"):
            portal_ready = True
        else:
            portal_reason = f"portal at {base} targets {health.get('target')!r}, not the local stack"
    except Exception as exc:  # noqa: BLE001 - any failure is "no portal", with the reason
        portal_reason = f"no local portal at {base}: {exc}"

    sla_report: dict | None = None
    sla_outcome: Outcome | None = None
    lifecycle_outcome: Outcome | None = None

    for row in defined:
        if row.id in excluded:
            outcomes.append(
                Outcome(
                    row.id,
                    row.group,
                    row.title,
                    row.requirement,
                    NOT_RUN,
                    "excluded by operator (--exclude)",
                    "row was not executed in this run",
                )
            )
            continue

        if row.kind == "command":
            outcomes.append(run_command(row))
            continue

        if row.kind == "evidence":
            outcomes.append(evaluate_evidence(row, records, today))
            continue

        if row.kind == "lifecycle":
            if not portal_ready:
                outcomes.append(
                    Outcome(row.id, row.group, row.title, row.requirement, NOT_RUN, portal_reason, "")
                )
                continue
            if lifecycle_outcome is None:
                cmd = ("python3", "tools/launch/lifecycle.py", "--base", base)
                probe = Row(
                    "CYCLE",
                    "lifecycle",
                    row.title,
                    row.requirement,
                    "command",
                    command=cmd,
                    timeout=600,
                )
                lifecycle_outcome = run_command(probe)
                lifecycle_outcome.id = row.id
                lifecycle_outcome.group = row.group
                lifecycle_outcome.title = row.title
                lifecycle_outcome.requirement = row.requirement
            outcomes.append(lifecycle_outcome)
            continue

        if row.kind == "sla":
            if not portal_ready:
                outcomes.append(
                    Outcome(row.id, row.group, row.title, row.requirement, NOT_RUN, portal_reason, "")
                )
                continue
            if sla_report is None and sla_outcome is None:
                import tempfile

                with tempfile.NamedTemporaryFile(suffix=".json", delete=False) as handle:
                    tmp = Path(handle.name)
                tmp.unlink(missing_ok=True)
                cmd = (
                    "python3",
                    "tools/launch/sla.py",
                    "--base",
                    base,
                    "--evidence",
                    str(ledger_path),
                    "--json",
                    str(tmp),
                )
                probe = Row("SLA", "sla", "SLAs", "", "command", command=cmd, timeout=900)
                sla_outcome = run_command(probe)
                try:
                    if tmp.exists():
                        sla_report = json.loads(tmp.read_text(encoding="utf-8"))
                finally:
                    tmp.unlink(missing_ok=True)
            if sla_report is None:
                outcomes.append(
                    Outcome(
                        row.id,
                        row.group,
                        row.title,
                        row.requirement,
                        FAIL if sla_outcome and sla_outcome.status == FAIL else NOT_RUN,
                        sla_outcome.measured if sla_outcome else "SLA validator did not run",
                        sla_outcome.detail if sla_outcome else "",
                    )
                )
                continue
            key = SLA_KEYS[row.id]
            entry = sla_report.get("rows", {}).get(key)
            if entry is None:
                outcomes.append(
                    Outcome(row.id, row.group, row.title, row.requirement, NOT_RUN, "not reported by sla.py", "")
                )
                continue
            status = entry.get("status", FAIL)
            outcomes.append(
                Outcome(
                    row.id,
                    row.group,
                    row.title,
                    row.requirement,
                    status,
                    entry.get("measured", ""),
                    entry.get("detail", ""),
                    command="python3 tools/launch/sla.py",
                    evidence=entry.get("evidence") or [],
                )
            )

    blockers = [o for o in outcomes if o.status != PASS]
    verdict = verdict_for(outcomes)
    git = subprocess.run(["git", "status", "--porcelain"], cwd=ROOT, capture_output=True, text=True)
    commit = subprocess.run(
        ["git", "rev-parse", "HEAD"], cwd=ROOT, capture_output=True, text=True
    ).stdout.strip()
    return {
        "version": 1,
        "checklist": "v1.0.0 public launch Go/No-Go (W14-01 §4)",
        "generated_at": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "commit": commit,
        "dirty": bool(git.stdout.strip()),
        "base": base,
        "rows": [asdict(o) for o in outcomes],
        "verdict": verdict,
        "blockers": [o.id for o in blockers],
        "passed": sum(1 for o in outcomes if o.status == PASS),
        "failed": sum(1 for o in outcomes if o.status == FAIL),
        "not_run": sum(1 for o in outcomes if o.status == NOT_RUN),
    }


def render_markdown(report: dict) -> str:
    lines = [
        f"**Verdict: {report['verdict']}** — commit `{report['commit'][:12]}`"
        + (" (dirty tree)" if report.get("dirty") else "")
        + f", {report['generated_at']}",
        "",
        f"{report['passed']} PASS, {report['failed']} FAIL, {report['not_run']} NOT_RUN of {len(report['rows'])} rows.",
        "",
        "| Row | Group | Requirement | Status | Measured |",
        "| :--- | :--- | :--- | :--- | :--- |",
    ]
    for row in report["rows"]:
        measured = str(row.get("measured", "")).replace("|", "\\|").replace("\n", " ")
        requirement = str(row.get("requirement", "")).replace("|", "\\|").replace("\n", " ")
        if len(measured) > 140:
            measured = measured[:137] + "…"
        lines.append(
            f"| `{row['id']}` | {row['group']} | {requirement} | **{row['status']}** | {measured} |"
        )
    if report["blockers"]:
        lines += ["", "**Blockers (NO_GO):** " + ", ".join(f"`{b}`" for b in report["blockers"])]
    return "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=(__doc__ or "").splitlines()[0])
    sub = parser.add_subparsers(dest="command", required=True)

    verify = sub.add_parser("verify-definition", help="check the checklist definition and ledger")
    verify.add_argument("--ledger", default=str(ev.DEFAULT_LEDGER))

    run = sub.add_parser("run", help="execute the checklist")
    run.add_argument("--base", default="http://127.0.0.1:8091", help="local portal origin")
    run.add_argument("--ledger", default=str(ev.DEFAULT_LEDGER))
    run.add_argument("--exclude", default="", help="comma-separated row ids to record as NOT_RUN")
    run.add_argument("--json", dest="json_out", default="")
    run.add_argument("--markdown", dest="markdown_out", default="")

    args = parser.parse_args(argv)

    if args.command == "verify-definition":
        problems = verify_definition(Path(args.ledger))
        if problems:
            for problem in problems:
                print(f"  problem: {problem}", file=sys.stderr)
            print("CHECKLIST DEFINITION: FAIL", file=sys.stderr)
            return 1
        print(f"CHECKLIST DEFINITION: PASS — {len(rows())} rows, every plan bullet covered")
        return 0

    excluded = {item.strip() for item in args.exclude.split(",") if item.strip()}
    unknown = excluded - {r.id for r in rows()}
    if unknown:
        print(f"error: --exclude names unknown rows: {sorted(unknown)}", file=sys.stderr)
        return 2

    try:
        report = run_all(base=args.base, ledger_path=Path(args.ledger), excluded=excluded)
    except ev.EvidenceError as exc:
        print(f"checklist: ERROR — {exc}", file=sys.stderr)
        return 2

    for row in report["rows"]:
        print(f"  [{row['status']:<7}] {row['id']:<14} {row['title']}")
        if row["status"] != PASS:
            print(f"              {row['measured']}")
    print(f"\nVERDICT: {report['verdict']} ({report['passed']} pass, {report['failed']} fail, {report['not_run']} not run)")
    if report["blockers"]:
        print("BLOCKERS: " + ", ".join(report["blockers"]))

    if args.json_out:
        Path(args.json_out).write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    if args.markdown_out:
        Path(args.markdown_out).write_text(render_markdown(report), encoding="utf-8")
    return 0 if report["verdict"] == "GO" else 1


if __name__ == "__main__":
    raise SystemExit(main())
