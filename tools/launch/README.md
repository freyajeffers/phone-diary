# v1.0.0 launch gate (W14-01)

`tools/release-gate.sh` runs the v1.0.0 public-launch Go/No-Go checklist from
`W14-01-phase27-master-integration-v1-launch.md` §4 as an executable gate, and writes the
evidence bundle a release record points at. It exits 0 only on **GO**.

```bash
# 1. a local portal from this checkout, and the signing function the publish step needs
(cd portal && PORT=8091 ./run.sh) &
npx supabase functions serve sign-policy --env-file supabase/functions/.env.local &

# 2. the gate (clean tree required; --allow-dirty is for a working run)
./tools/release-gate.sh --base http://127.0.0.1:8091 --label v1.0.0
```

Output lands in `release-evidence/` (gitignored):

| File | Contents |
| :--- | :--- |
| `release-evidence-<label>.json` | every row's status, measured value, output tail, duration |
| `release-evidence-<label>.md` | the same as a Markdown table with the verdict and blockers |
| `release-evidence-<label>.txt` | sealed summary: commit, tree state, SHA-256 of the two files above, verdict |

## The 16 rows

| Group | Rows | What produces the verdict |
| :--- | :--- | :--- |
| technical | `TECH-SUITES` | `tools/check-ci.sh` — a11y layers, visual matrices, i18n, licence audit, governance, portal gate (pgTAP/units/e2e/first-run/home), red team, search bench, HIL offline, witnessing, Android gates, release plumbing, reproducible double build |
| technical | `TECH-FUNCTIONS` | `tools/test-functions.sh` — Edge Function contract/envelope/push/SSRF/delivery/auth suites and the no-CDN-import gate |
| technical | `TECH-DPC` | `tools/verify-dpc-manifest.sh --allow-debug --apk android/app/build/outputs/apk/debug/app-debug.apk` |
| technical | `TECH-WCAG` | `portal/test/a11y/axe.test.mjs` + `pa11y.test.mjs` (WCAG 2.2 AA tags) |
| technical | `TECH-PII` | `portal/test/pii-log-linter.test.mjs` + `observability.test.mjs` |
| lifecycle | `CYCLE` | `tools/launch/lifecycle.py` — the four-phase scenario over a real fixture |
| sla | `SLA-BATTERY`, `SLA-BANDWIDTH`, `SLA-PUSH`, `SLA-PORTAL`, `SLA-STORAGE`, `SLA-SEARCH` | `tools/launch/sla.py` |
| hardware | `HW-HIL`, `HW-SOAK` | `docs/release/evidence-ledger.json` |
| ops-legal | `OPS-DR`, `LEGAL-WPD4` | `docs/release/evidence-ledger.json` |

**A NOT_RUN is a blocker, exactly like a FAIL.** The gate's verdict is GO only when all 16
rows are PASS. `--exclude ID,ID` records a row as NOT_RUN with "excluded by operator" so
a partial working run names what it did not run rather than hiding it. The same applies
to hardware and legal rows with no evidence record: the checklist says
`NOT_RUN — no measured record in docs/release/evidence-ledger.json`.

## The four-phase scenario (`lifecycle.py`)

Walks one synthetic family through W14-01 §3 and asserts each cross-phase seam against
the database afterwards:

1. **Zero-touch onboarding** — fresh parent account → magic-link sign-in through the
   portal callback → family created → provisioning token → phone account redeems the
   token for an 8-character pairing code → `rpc_enroll_device_v1` with a real Ed25519
   public key → provisioning attribution → capability report (including `envelope_v2`)
   and heartbeat.
2. **Daily governance & resilience** — parent publishes a signed policy through the
   portal (`envelope_version = 2`, signature, body hash) → phone fetches and
   acknowledges it → events and a usage bucket upload → parent diary read appends a
   content-free `READ_SENSITIVE_DATA` audit row → parent pause reaches the phone and is
   acknowledged `applied` → child time request is answered with a signed bonus command
   → portal seals a `PDSN` offline bundle.
3. **Supply chain & self-healing** — parent's `check_update` command reaches the phone;
   a second signed revision supersedes the first and the phone applies it.
4. **Clean graduation** — trust level `graduated` recorded → graduation manifest
   downloaded and audited (`GRADUATION_MANIFEST`) → device export's
   `x-manifest-sha256` equals the served bytes.

Steps that only exist on a handset (hardware Key Attestation, SQLCipher open, Airplane
Mode enforcement, LKG rollback / drift reconciler, PIN-gated Device Owner offboarding)
are recorded as **SKIP_DEVICE** with the automated test that covers the decision. A skip
is not a pass; the evidence ledger rows and the HIL bench are where those claims live.

The fixture is deleted in a `finally` block through the transaction-local
`app.fixture_rewind` path the portal harnesses use; `--keep` leaves it for inspection.

## The six SLAs (`sla.py`)

| SLA | How it is measured |
| :--- | :--- |
| `SLA-BATTERY` | Evidence ledger (`SLA-BATTERY`): 48 h soak, `hours >= 48`, per-device `daily_drain_percent < 2.0` for both a `device_owner: true` and a `device_owner: false` device |
| `SLA-BANDWIDTH` | (a) source audit — both `SilentUpdaterWorker` registrations must require `NetworkType.UNMETERED`; (b) measured `rpc_sync_v1` response × 2,880 syncs/month (15-min default) < 15 MB |
| `SLA-PUSH` | Evidence ledger (`SLA-PUSH-LATENCY`): `p95_seconds < 5.0` with `samples > 0` |
| `SLA-PORTAL` | 48 timed GETs over 6 pages: p95 < 200 ms, zero inline JS, script tags on governance pages = 0 (the device page may opt in to `/assets/device-refresh.js`) |
| `SLA-STORAGE` | daily-summary row measured with `pg_column_size` inside a rolled-back transaction < 500 B; `pg_database_size` < 75% of 500 MB; `job_storage_circuit_breaker_v1` present |
| `SLA-SEARCH` | `node tools/eval/search-bench.mjs --scale 2000 --json …`: MRR@5 ≥ 0.85, Hit@1 ≥ 0.75, hybrid p95 < 250 ms |

A handset SLA with no ledger record is NOT_RUN. The record shape is documented in
`tools/launch/evidence.py`; the repository ledger is
`docs/release/evidence-ledger.json` (schema 1, currently zero records — every
hardware/legal row is therefore `NOT_RUN` until a drill, soak or sign-off is recorded).

## Self-checks

```bash
python3 tools/launch/test_launch_gate.py         # 32 negative controls, no portal/DB needed
python3 tools/launch/checklist.py verify-definition  # every plan bullet covered, ledger parses
python3 tools/launch/evidence.py --check         # ledger shape and evidence paths
```

All three run in `tools/check-ci.sh` (section "launch gate") and in the CI `deploy` job,
and `tools/test-ci-config.sh` asserts the workflow keeps them — a dropped checklist row
or malformed ledger fails a pull request, not launch day.
