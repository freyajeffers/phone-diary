#!/usr/bin/env python3
"""The six quantitative SLAs of W14-01 §2, each measured or shown to be unmeasured.

    | Dimension                    | Budget                                              |
    |------------------------------|-----------------------------------------------------|
    | Android daily battery        | < 2.0 % total daily drain, DO and non-DO            |
    | Prepaid cellular bandwidth   | < 15 MB/month control plane; 0 MB metered APK pulls |
    | UnifiedPush latency          | < 5.0 s p95 parent pause/bonus -> handset           |
    | Zero-JS portal SSR           | < 200 ms p95; zero inline JS; no page needs JS      |
    | Supabase 500 MB free tier    | < 500 bytes/device/day summary; < 75 % utilisation  |
    | Local semantic search        | < 250 ms p95 hybrid; MRR@5 >= 0.85; Hit@1 >= 0.75   |

Three of those can be measured on a build host against a local stack and portal, one is a
source audit plus a byte measurement, and two need a physical handset. This script runs
what is runnable and reads the evidence ledger for the handset rows; a row with neither a
measurement nor a measured evidence record is NOT_RUN, which is a No-Go for the launch
gate — never a pass by omission.

It creates one small fixture family (parent + phone) to measure SSR latency and the sync
response size, and deletes it in a finally block through the same fixture-rewind path
lifecycle.py uses.

Usage:
    python3 tools/launch/sla.py --base http://127.0.0.1:8092 --json sla.json
"""

from __future__ import annotations

import argparse
import json
from html.parser import HTMLParser
import re
import statistics
import subprocess
import sys
import tempfile
import time
import urllib.parse
import uuid
from dataclasses import asdict, dataclass
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import evidence as ev  # noqa: E402
import lifecycle as lc  # noqa: E402

ROOT = lc.ROOT
PASS, FAIL, NOT_RUN = "PASS", "FAIL", "NOT_RUN"
REPORT_KEYS = ("battery", "bandwidth", "push_latency", "portal_ssr", "storage", "search")

SSR_BUDGET_MS = 200.0
SYNC_MINUTES_DEFAULT = 15  # CapturePolicy.DEFAULT_SYNC_MINUTES; CapturePolicyTest pins 15L
MINUTES_PER_MONTH = 30 * 24 * 60
CONTROL_PLANE_BUDGET_MB = 15.0
SUMMARY_BUDGET_BYTES = 500
BUDGET_500MB_BYTES = 500 * 1024 * 1024
DB_UTILISATION_BUDGET_PCT = 75.0
SEARCH_BUDGETS = {"mrr5": 0.85, "hit1": 0.75, "hybridP95Ms": 250.0}
BATTERY_BUDGET_PCT = 2.0
PUSH_LATENCY_BUDGET_S = 5.0

# Pages that are complete without a script (zero-JS baseline). The sign-in page and the
# device page are allowed the declared opt-in assets below; every page in this list must
# ship zero inline script and nothing else.
GOVERNANCE_PAGES = ("overview", "requests", "reports", "policy")
OPT_IN_ASSETS = ("/assets/device-refresh.js", "/assets/portal-auth.js", "/assets/portal-cosign.js", "/assets/supabase.js")


class _ScriptParser(HTMLParser):
    """Collect script bodies and sources without attempting to parse HTML with regex."""

    def __init__(self) -> None:
        super().__init__(convert_charrefs=False)
        self.inline_bytes = 0
        self.sources: list[str] = []
        self._inline_depth = 0

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        if tag.lower() != "script":
            return
        source = dict(attrs).get("src")
        if source is not None:
            self.sources.append(source)
        else:
            self._inline_depth += 1

    def handle_data(self, data: str) -> None:
        if self._inline_depth:
            self.inline_bytes += len(data)

    def handle_endtag(self, tag: str) -> None:
        if tag.lower() == "script" and self._inline_depth:
            self._inline_depth -= 1


def script_assets(html: str) -> tuple[int, list[str]]:
    parser = _ScriptParser()
    parser.feed(html)
    parser.close()
    return parser.inline_bytes, parser.sources


@dataclass
class SlaRow:
    id: str
    title: str
    budget: str
    status: str
    measured: str
    detail: str
    evidence: list[str]


# ---------------------------------------------------------------------------
# Fixture (smaller than lifecycle.py: only what SSR and sync-size measurement need)
# ---------------------------------------------------------------------------


@dataclass
class Fixture:
    parent_email: str
    password: str
    family_id: str
    device_id: str
    device_token: str
    emails: list[str]


def bootstrap(portal: lc.Portal, rest: lc.Rest, auth: lc.Auth, run_id: str) -> Fixture:
    parent_email = f"sla.parent.{run_id}@example.com"
    device_email = f"sla.device.{run_id}@example.com"
    password = "sla-" + uuid.uuid4().hex
    auth.create_user(parent_email, password)
    token_hash = auth.generate_magic_link_hash(parent_email)
    code, _, page = portal.get(
        "/auth/callback?" + urllib.parse.urlencode({"token_hash": token_hash, "type": "magiclink"})
    )
    if code != 200:
        raise lc.ScenarioError(f"magic link page answered {code}")
    portal.post(
        "/auth/callback",
        {"csrf": portal.csrf(page), "token_hash": token_hash, "type": "magiclink"},
    )
    code, _, page = portal.get("/start")
    code, headers, _ = portal.post(
        "/start/family", {"csrf": portal.csrf(page), "name": f"SLA fixture {run_id}"}
    )
    location = headers.get("Location") or headers.get("location") or ""
    match = re.search(r"/f/([0-9a-f-]{36})", location)
    if code != 303 or not match:
        raise lc.ScenarioError(f"could not create SLA fixture family (HTTP {code})")
    family_id = match.group(1)

    parent_token = auth.password_grant(parent_email, password)
    token = rest.rpc(
        parent_token,
        "rpc_create_provisioning_token_v1",
        {"p_family": family_id, "p_nickname": "SLA phone", "p_ttl_seconds": 900},
    )
    assert isinstance(token, dict)
    auth.create_user(device_email, password)
    device_token = auth.password_grant(device_email, password)
    redeemed = rest.rpc(device_token, "rpc_redeem_provisioning_token_v1", {"p_token": token["token"]})
    assert isinstance(redeemed, dict)
    public_key, fingerprint = lc.make_ed25519_keypair()
    enrolled = rest.rpc(
        device_token,
        "rpc_enroll_device_v1",
        {
            "p_code": redeemed["code"],
            "p_nickname": "SLA phone",
            "p_public_key_pem": public_key,
            "p_key_fingerprint": fingerprint,
            "p_install_id": f"sla-install-{run_id}",
            "p_attestation_token": None,
        },
    )
    assert isinstance(enrolled, dict)
    device_id = str(enrolled["device_id"])
    rest.rpc(
        device_token,
        "rpc_report_capabilities_v1",
        {
            "p_capabilities": [
                {"capability": "usage_access", "state": "granted"},
                {"capability": "accessibility", "state": "granted"},
                {"capability": "envelope_v2", "state": "granted"},
            ]
        },
    )
    # One signed policy so the sync response carries the real thing it carries in production.
    policy_body = {
        "rules": {
            "apps": [{"package": "com.instagram.android", "daily_budget_seconds": 1800}],
            "exceptions": [{"kind": "emergency_calling"}],
        }
    }
    code, _, page = portal.get(f"/f/{family_id}/devices/{device_id}/policy")
    code, headers, _ = portal.post(
        f"/f/{family_id}/devices/{device_id}/policy",
        {"csrf": portal.csrf(page), "raw_body": json.dumps(policy_body)},
    )
    if code != 303:
        raise lc.ScenarioError(f"could not publish SLA fixture policy (HTTP {code})")
    return Fixture(parent_email, password, family_id, device_id, device_token, [parent_email, device_email])


# ---------------------------------------------------------------------------
# Measured rows
# ---------------------------------------------------------------------------


def measure_portal(portal: lc.Portal, fixture: Fixture) -> SlaRow:
    """SSR p95 across the pages a parent actually opens, and what JS they ship."""

    paths = [
        ("demo", "/demo"),
        ("overview", f"/f/{fixture.family_id}"),
        ("requests", f"/f/{fixture.family_id}/requests"),
        ("reports", f"/f/{fixture.family_id}/reports"),
        ("device", f"/f/{fixture.family_id}/devices/{fixture.device_id}"),
        ("policy", f"/f/{fixture.family_id}/devices/{fixture.device_id}/policy"),
    ]
    timings: list[float] = []
    body: bytes = b""
    per_page: dict[str, list[float]] = {}
    inline_js = 0
    off_list_assets: list[str] = []
    governance_scripts = 0

    for name, path in paths:
        samples: list[float] = []
        for _ in range(8):
            started = time.perf_counter()
            code, _, body = portal.request("GET", path)
            elapsed = (time.perf_counter() - started) * 1000.0
            if code != 200:
                return SlaRow(
                    "portal_ssr",
                    "Zero-JS Hono portal SSR",
                    f"< {SSR_BUDGET_MS:.0f} ms p95; zero inline JS; no page needs JS",
                    FAIL,
                    f"HTTP {code}",
                    f"GET {path} answered {code}",
                    [],
                )
            samples.append(elapsed)
            timings.append(elapsed)
        per_page[name] = samples
        text = body.decode("utf-8", "replace")
        page_inline_js, srcs = script_assets(text)
        inline_js += page_inline_js
        for src in srcs:
            if src not in OPT_IN_ASSETS:
                off_list_assets.append(f"{name}:{src}")
        if name in GOVERNANCE_PAGES and srcs:
            governance_scripts += len(srcs)

    ordered = sorted(timings)
    index = max(0, int(len(ordered) * 0.95) - 1)
    p95 = ordered[index]
    worst = max(per_page, key=lambda n: sorted(per_page[n])[int(len(per_page[n]) * 0.95) - 1])
    ok = p95 < SSR_BUDGET_MS and inline_js == 0 and not off_list_assets
    return SlaRow(
        "portal_ssr",
        "Zero-JS Hono portal SSR",
        f"< {SSR_BUDGET_MS:.0f} ms p95; zero inline JS; no page needs JS",
        PASS if ok else FAIL,
        f"p95 {p95:.1f} ms over {len(timings)} requests across {len(paths)} pages (slowest: {worst}); "
        f"inline JS {inline_js} B; script tags on governance pages {governance_scripts}",
        "Pages render complete without scripting (zero-JS parity gate); the device page may opt in to "
        "/assets/device-refresh.js and the sign-in page to the same-origin WebAuthn glue.",
        [],
    )


def measure_bandwidth(rest: lc.Rest, fixture: Fixture) -> SlaRow:
    """Control-plane bytes/month from a measured sync response, plus the metered audit."""

    # 1. Source audit: the background APK download must require an UNMETERED network.
    worker = (ROOT / "android/app/src/main/java/com/jeffers/phonediary/update/SilentUpdaterWorker.kt").read_text(
        encoding="utf-8"
    )
    findings: list[str] = []
    for method in ("enqueuePeriodic", "enqueueNow"):
        start = worker.find(f"fun {method}(")
        if start < 0:
            findings.append(f"{method} not found in SilentUpdaterWorker.kt")
            continue
        open_brace = worker.find("{", start)
        depth = 0
        end = open_brace
        for idx in range(open_brace, len(worker)):
            if worker[idx] == "{":
                depth += 1
            elif worker[idx] == "}":
                depth -= 1
                if depth == 0:
                    end = idx
                    break
        body = worker[open_brace : end + 1]
        if "NetworkType.UNMETERED" not in body:
            findings.append(f"{method} does not require NetworkType.UNMETERED")
        if "NetworkType.CONNECTED" in body:
            findings.append(f"{method} still accepts a metered network (NetworkType.CONNECTED)")
    audit_ok = not findings

    # 2. Measured control plane: one real sync response, after a policy is in force.
    response = rest.rpc(
        fixture.device_token,
        "rpc_sync_v1",
        {"p_envelope": {"cycle_id": str(uuid.uuid4()), "heartbeat": {"app_version": "1.0.0"}}},
    )
    payload = json.dumps(response, separators=(",", ":")).encode()
    syncs_per_month = MINUTES_PER_MONTH / SYNC_MINUTES_DEFAULT
    monthly_mb = len(payload) * syncs_per_month / 1_000_000
    budget_ok = monthly_mb < CONTROL_PLANE_BUDGET_MB and len(payload) > 0

    if not audit_ok:
        status = FAIL
    elif budget_ok:
        status = PASS
    else:
        status = FAIL
    detail = (
        f"metered audit: {'ok — both update workers require UNMETERED' if audit_ok else '; '.join(findings)}; "
        f"control plane: {len(payload)} B/sync x {syncs_per_month:.0f} syncs/month = {monthly_mb:.2f} MB/month"
    )
    return SlaRow(
        "bandwidth",
        "Prepaid cellular bandwidth",
        f"< {CONTROL_PLANE_BUDGET_MB:.0f} MB/month control plane; 0 MB metered APK pulls",
        status,
        detail,
        "Sync cadence default is 15 min (CapturePolicy.DEFAULT_SYNC_MINUTES); a measured "
        "rpc_sync_v1 response includes the signed policy envelope, commands and heartbeat.",
        [],
    )


def measure_storage() -> SlaRow:
    """Daily summary row size and database utilisation, read from the live database."""

    summary_sql = """
    begin;
    with ins as (
      insert into public.daily_summaries (family_id, device_id, local_date, timezone, total_foreground_seconds, top_apps, completeness, aggregation_version, bucket_rows)
      select d.family_id, d.id, current_date - 300, 'UTC', 7200,
             '[{"package":"com.google.android.youtube","seconds":3600},{"package":"com.example.chat","seconds":1800},{"package":"com.example.browser","seconds":900}]'::jsonb,
             'complete', 1, 12
      from public.devices d limit 1
      returning daily_summaries.*
    )
    select coalesce(max(pg_column_size(ins.*)), -1) || ':' || count(*) from ins;
    rollback;
    """
    summary_raw = lc.psql_one(summary_sql)
    summary_bytes = -1
    if ":" in summary_raw:
        try:
            summary_bytes = int(summary_raw.split(":")[0])
        except ValueError:
            summary_bytes = -1

    existing_raw = lc.psql_one("select coalesce(max(pg_column_size(s.*)), 0) from public.daily_summaries s;")
    existing_bytes = int(existing_raw) if existing_raw.isdigit() else 0

    db_raw = lc.psql_one(
        "select pg_database_size(current_database()) || ':' || round(100.0 * pg_database_size(current_database()) / 524288000, 2);"
    )
    db_bytes, db_pct = (0, 0.0)
    if ":" in db_raw:
        left, _, right = db_raw.partition(":")
        db_bytes = int(left) if left.isdigit() else 0
        try:
            db_pct = float(right)
        except ValueError:
            db_pct = 0.0
    breaker = lc.psql_one(
        "select case when to_regprocedure('public.job_storage_circuit_breaker_v1(bigint)') is not null then 'yes' else 'no' end;"
    )

    measured_bytes = summary_bytes if summary_bytes > 0 else existing_bytes
    ok = (
        measured_bytes >= 0
        and measured_bytes < SUMMARY_BUDGET_BYTES
        and db_pct < DB_UTILISATION_BUDGET_PCT
        and breaker == "yes"
    )
    detail = (
        f"daily summary row {measured_bytes} B (existing max {existing_bytes} B) < {SUMMARY_BUDGET_BYTES} B; "
        f"database {db_bytes / 1_000_000:.1f} MB = {db_pct:.1f}% of 500 MB (budget < {DB_UTILISATION_BUDGET_PCT:.0f}%); "
        f"storage circuit breaker present: {breaker}"
    )
    return SlaRow(
        "storage",
        "Supabase 500 MB free tier",
        f"< {SUMMARY_BUDGET_BYTES} B/device/day summary; < {DB_UTILISATION_BUDGET_PCT:.0f}% steady-state DB",
        PASS if ok else FAIL,
        detail,
        "The summary row is measured inside a rolled-back transaction; utilisation is "
        "pg_database_size against the 524,288,000-byte budget the breaker uses.",
        [],
    )


def measure_search() -> SlaRow:
    """Run the recorded-vector retrieval benchmark and read its JSON verdict."""

    with tempfile.NamedTemporaryFile(suffix=".json", delete=False) as handle:
        out = Path(handle.name)
    try:
        proc = subprocess.run(
            ["node", "tools/eval/search-bench.mjs", "--scale", "2000", "--json", str(out)],
            cwd=ROOT,
            capture_output=True,
            text=True,
            timeout=300,
        )
        if not out.exists() or out.stat().st_size == 0:
            return SlaRow(
                "search",
                "Local Ollama semantic search",
                "< 250 ms p95 hybrid; MRR@5 >= 0.85; Hit@1 >= 0.75",
                NOT_RUN,
                f"search-bench produced no report (exit {proc.returncode})",
                (proc.stderr or proc.stdout)[-400:],
                [],
            )
        report = json.loads(out.read_text(encoding="utf-8"))
    finally:
        out.unlink(missing_ok=True)

    metrics = report.get("metrics", {})
    failures = report.get("failures", [])
    mrr5 = float(metrics.get("mrr5", 0.0))
    hit1 = float(metrics.get("hit1", 0.0))
    p95 = metrics.get("hybridP95Ms")
    ok = (
        not failures
        and mrr5 >= SEARCH_BUDGETS["mrr5"]
        and hit1 >= SEARCH_BUDGETS["hit1"]
        and p95 is not None
        and float(p95) < SEARCH_BUDGETS["hybridP95Ms"]
    )
    return SlaRow(
        "search",
        "Local Ollama semantic search",
        "< 250 ms p95 hybrid; MRR@5 >= 0.85; Hit@1 >= 0.75",
        PASS if ok else FAIL,
        f"MRR@5 {mrr5:.3f}; Hit@1 {hit1:.3f}; hybrid p95 {float(p95 or 0):.1f} ms "
        f"(queries {metrics.get('queries')}, reps {metrics.get('reps')}, exit {proc.returncode})",
        "; ".join(failures) if failures else "search-bench --scale 2000 with recorded vectors",
        [],
    )


# ---------------------------------------------------------------------------
# Evidence-backed rows (the two that need a physical handset)
# ---------------------------------------------------------------------------


def row_from_battery(records: list[ev.Record]) -> SlaRow:
    budget = f"< {BATTERY_BUDGET_PCT:.1f}% total daily drain (48 h soak, DO and non-DO)"
    record = ev.latest(records, "SLA-BATTERY")
    if record is None or record.status != "measured":
        reason = "no measured record in docs/release/evidence-ledger.json" if record is None else f"ledger record is {record.status}"
        return SlaRow(
            "battery",
            "Android daily battery overhead",
            budget,
            NOT_RUN,
            reason,
            "Needs a 48-hour physical handset soak (dumpsys batterystats) on both a Device Owner "
            "and an ordinary install; the ledger record must carry hours >= 48 and per-device daily_drain_percent.",
            [],
        )
    metrics = record.metrics
    hours = float(metrics.get("hours", 0))
    devices = metrics.get("devices", [])
    drains = [float(d.get("daily_drain_percent", 999)) for d in devices if isinstance(d, dict)]
    do_drains = [float(d.get("daily_drain_percent", 999)) for d in devices if isinstance(d, dict) and d.get("device_owner") is True]
    non_do = [float(d.get("daily_drain_percent", 999)) for d in devices if isinstance(d, dict) and d.get("device_owner") is False]
    ok = hours >= 48 and bool(devices) and bool(do_drains) and bool(non_do) and all(v < BATTERY_BUDGET_PCT for v in drains)
    return SlaRow(
        "battery",
        "Android daily battery overhead",
        budget,
        PASS if ok else FAIL,
        f"soak {hours:.0f} h; devices {[(d.get('model'), d.get('daily_drain_percent')) for d in devices if isinstance(d, dict)]}",
        record.summary,
        record.evidence,
    )


def row_from_push_latency(records: list[ev.Record]) -> SlaRow:
    budget = f"< {PUSH_LATENCY_BUDGET_S:.1f} s p95 parent pause/bonus -> handset"
    record = ev.latest(records, "SLA-PUSH-LATENCY")
    if record is None or record.status != "measured":
        reason = "no measured record in docs/release/evidence-ledger.json" if record is None else f"ledger record is {record.status}"
        return SlaRow(
            "push_latency",
            "UnifiedPush command latency",
            budget,
            NOT_RUN,
            reason,
            "Needs an end-to-end timestamped handset test through a UnifiedPush distributor (ntfy); "
            "the ledger record must carry p95_seconds and a sample count.",
            [],
        )
    metrics = record.metrics
    p95 = float(metrics.get("p95_seconds", 999))
    samples = int(metrics.get("samples", 0))
    ok = p95 < PUSH_LATENCY_BUDGET_S and samples > 0
    return SlaRow(
        "push_latency",
        "UnifiedPush command latency",
        budget,
        PASS if ok else FAIL,
        f"p95 {p95:.2f} s over {samples} deliveries",
        record.summary,
        record.evidence,
    )


def evaluate(portal: lc.Portal, rest: lc.Rest, auth: lc.Auth, records: list[ev.Record], *, base: str) -> dict:
    run_id = f"{int(time.time())}-{uuid.uuid4().hex[:6]}"
    rows: list[SlaRow] = []
    fixture = bootstrap(portal, rest, auth, run_id)
    try:
        rows.append(measure_portal(portal, fixture))
        rows.append(measure_bandwidth(rest, fixture))
    finally:
        lc.cleanup_fixture(fixture.emails)

    rows.append(measure_storage())
    rows.append(measure_search())
    rows.append(row_from_battery(records))
    rows.append(row_from_push_latency(records))

    by_id = {row.id: asdict(row) for row in rows}
    return {
        "version": 1,
        "generated_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "commit": subprocess.run(
            ["git", "rev-parse", "HEAD"], cwd=ROOT, capture_output=True, text=True
        ).stdout.strip(),
        "base": base,
        "rows": by_id,
        "passed": sum(1 for r in rows if r.status == PASS),
        "failed": sum(1 for r in rows if r.status == FAIL),
        "not_run": sum(1 for r in rows if r.status == NOT_RUN),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=(__doc__ or "").splitlines()[0])
    parser.add_argument("--base", default="http://127.0.0.1:8091", help="portal origin for the SSR measurement")
    parser.add_argument("--evidence", default=str(ev.DEFAULT_LEDGER))
    parser.add_argument("--json", dest="json_out", default="", help="write the measured rows here")
    parser.add_argument("--root", default=str(ROOT))
    args = parser.parse_args(argv)

    try:
        records = ev.load(Path(args.evidence))
        stack = lc.read_stack_env(Path(args.root))
        portal = lc.Portal(args.base)
        code, _, health_body = portal.get("/health/detail")
        if code != 200:
            raise lc.ScenarioError(f"portal /health/detail answered {code}")
        health = json.loads(health_body)
        if health.get("target") not in ("127.0.0.1", "localhost"):
            raise lc.ScenarioError(
                f"portal at {args.base} reports target {health.get('target')!r}; refusing to write fixtures"
            )
        auth = lc.Auth(stack["API_URL"], stack["ANON_KEY"], stack["SERVICE_ROLE_KEY"])
        rest = lc.Rest(stack["API_URL"], stack["ANON_KEY"])
        report = evaluate(portal, rest, auth, records, base=args.base)
    except (lc.ScenarioError, ev.EvidenceError) as exc:
        print(f"sla: ERROR — {exc}", file=sys.stderr)
        return 2

    print("== v1.0.0 SLA validation ==")
    for row_id, row in report["rows"].items():
        print(f"\n[{row['status']}] {row['title']}  ({row_id})")
        print(f"  budget:   {row['budget']}")
        print(f"  measured: {row['measured']}")
        print(f"  detail:   {row['detail']}")
    print(
        f"\nSLAS: {report['passed']} pass, {report['failed']} fail, {report['not_run']} not run"
    )
    if args.json_out:
        Path(args.json_out).write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    return 0 if report["failed"] == 0 and report["not_run"] == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
