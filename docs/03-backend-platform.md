# Backend platform: placement, config, deployment, SLOs

> Part of the Phone Diary specification. Index: [README](../README.md) · §13, §13.1, §13.15, §13.16, §13.17, §13.20

## 13. Backend and parent portal — implementation specification

Section 12 defines what the backend must do. This section defines how it is built, what its tables and routes are, how a policy travels from an editor form to an offline Android device, what the parent sees on each screen, and what evidence proves each of those things works.

### 13.1 Platform architecture

#### Platform split for the free tier

Supabase free tier is the **data plane**. It provides Postgres (500 MB), Auth (50k MAU), Storage (1 GB), RLS, and PostgREST. It does not provide automatic backups, custom domains, read replicas, or long-running compute, and a free project pauses after one week of inactivity.

**Rule: REST and RPC first; a function only when SQL cannot do the job.** PostgREST is the API. Reads are views, every mutation is a `security definer` RPC, and scheduled work is SQL run by `pg_cron`.

| Workload | Where | Why |
|---|---|---|
| Reads | PostgREST views + RLS | no compute required |
| Enrollment, heartbeat, ingest, policy fetch/ack, commands | RPC functions | one transaction, RLS-consistent, no extra hop |
| Aggregation, retention, alerting, keepalive | SQL functions run by `pg_cron` | no HTTP, no compute tier |
| Policy signing | Edge Function (`sign-policy`) | Postgres has no Ed25519 primitive |
| Push delivery | optional Edge Function (`notify-push`) | UnifiedPush; no Play Services needed; polling is the default (§19.1) |
| Device attestation | Key Attestation verified in SQL | no Google servers; captured once at enrollment (§19.3) |
| Email alerts | `pg_net` from cron | static API key, no signing |
| Portal HTML | self-hosted | no custom domain on the free tier |
| `pg_dump` backups and restore drills | self-hosted | cannot run from SQL |

One Edge Function is required (policy signing); push is an optional accelerator. Everything else is REST, RPC, or cron.

| Concern | Mechanism | Notes |
|---|---|---|
| Relational store | Supabase Postgres | 500 MB budget, RLS on every table |
| Human auth | Supabase Auth | portal and Android both use it; the portal keeps its own session cookie |
| Device auth | anonymous Supabase user bound to a `devices` row | JWT carries `is_anonymous`; RLS keys on `auth.uid()` |
| Portal reads/writes | self-hosted portal → Postgres through the session pooler | RLS applies with the user's JWT |
| Device ingest | `rpc_ingest_events` / `rpc_ingest_usage` | batches of ≤500 in one transaction |
| Policy signing | `sign-policy` returns a signature; `rpc_publish_policy` stores it | key never touches SQL |
| Object storage | Supabase Storage, 1 GB | exports expire in 24 h; portal assets served by the host |
| Scheduled work | `pg_cron` running SQL functions directly | ≤8 concurrent jobs, ≤10 min each |
| Push | `notify-push` Edge Function | UnifiedPush distributor endpoint per device in `push_endpoints`; no Google account |
| Backups | host runs `supabase db dump` nightly plus Storage sync | mandatory on the free tier |

#### Non-negotiable platform rules

1. `service_role` never ships in the Android app or the portal bundle. It exists only inside Edge Functions and CI.
2. `anon` receives no grants on tenant tables. `authenticated` receives only the operations its policies allow.
3. Every table in an exposed schema has RLS enabled **and** its default grants revoked. A policy without a revoke is not a control.
4. Multi-statement privileged work runs inside one Postgres function or one Edge Function invocation, not as a client-side sequence.
5. Anything the client must not forge — policy revisions, enrollment, signing, deletion — is written by a security-definer function or an Edge Function, never by a direct table insert.
6. Business rules live in SQL functions and function code that are version-controlled, reviewed, and tested; they are not expressed as dashboard-only configuration.

#### Repository layout

```text
phone-diary/
├── android-app/                 # Kotlin, Compose
├── portal/                      # server-rendered parent dashboard (self-hosted)
│   ├── src/routes/
│   ├── src/views/
│   ├── src/lib/                 # db, auth, queries, formatting
│   └── public/                  # CSS and the small enhancement bundle
├── server/
│   ├── api/                     # device endpoints
│   ├── worker/                  # jobs, exports, notifications, backups
│   └── shared/                  # auth guard, tenant guard, signing, redaction
├── supabase/
│   ├── migrations/              # reviewed timestamped SQL
│   ├── seed.sql                 # synthetic local data only
│   ├── tests/                   # pgTAP RLS and policy suites
│   └── config.toml
├── ops/                         # systemd units, reverse proxy, backup scripts
├── contracts/                   # schemas, event taxonomy, policy schema
└── docs/
```

#### Service inventory

| Component | Type | Exposure | Responsibilities |
|---|---|---|---|
| `v_*` views | SQL views | `/rest/v1/<view>` | read models, RLS-filtered |
| `rpc_*` functions (~20) | SQL functions | `/rest/v1/rpc/<name>` | every mutation |
| `job_*` functions | SQL functions | not exposed | aggregation, retention, alerts, keepalive |
| `sign-policy` | Edge Function | `functions/v1/sign-policy` | Ed25519 signature over canonical bytes |
| `notify-push` | optional Edge Function | `functions/v1/notify-push` | UnifiedPush wake-ups; service-role only; calls `job_push_due_v1` / `job_push_outcome_v1` |
| Key Attestation check | SQL, inside `rpc_enroll_device_v1` | none | verifies the device certificate chain once (§19.3) |
| `portal` | Node 22 (Next standalone) or Bun | `portal.<domain>` | SSR pages, forms, session cookie |
| `ops` | Node/Python CLI on a timer | none | `db dump`, restore drill, large exports |

The RPC catalog is specified in §13.6.

#### Free-tier limits that shape the design

| Limit | Free-tier value | Consequence |
|---|---|---|
| Database size | 500 MB | raw events 7–14 days, aggregate early, alarm at 75% |
| File storage | 1 GB | exports expire in 24 h, media off by default |
| Egress | 5 GB per month | cache portal assets, no large media downloads |
| Active projects | 2 | staging and production only; local stack for development |
| Project pausing | after 1 week of inactivity | daily keepalive request, alert on failure, documented unpause |
| Backups | none automatic | nightly `supabase db dump` off-site, weekly restore drill |
| Custom domain | paid add-on | portal and API keep their own domain; Supabase URL stays internal |
| Edge Function wall clock | 150 s | only signing and push use a function |
| Edge Function CPU | 2 s | pushes SQL work into RPC instead |
| Cron guidance | docs recommend ≤ 8 concurrent jobs, ≤ 10 min each | chunk work so no run approaches 10 min |
| Direct Postgres | IPv6 only | use the session pooler from the host |

#### The 500 MB budget, as enforced

Three limits keep the measured ceiling true rather than aspirational:

- `job_offload_excess_v1` keeps the newest **2,000 live events per device** — the figure §13.20 measures against — and offloads the rest to `archived_device_events`, where every read path still sees them. Blocked-app events are excluded from the count and never moved (§22.4).
- `rpc_ingest_events_v1` refuses a batch that would exceed **2,000 events in a rolling hour** with `PT429`. The phone keeps its queue and retries, so a runaway producer costs its own latency, not the household's storage.
- `job_storage_circuit_breaker_v1` measures `pg_database_size(current_database())` twice an hour: an operator alert at **75%**, archived rows past 90 days deleted in bounded batches at **85%**, and at **95%** the archive horizon drops to 30 days, archived vectors are dropped (the largest per-row cost; live ones would be immediately re-embedded) and expired live events are offloaded immediately. `audit_log` refuses deletes by trigger, and no code path in the breaker names a policy, key, device or user table.

#### Connection strategy

- PostgREST and RPC calls use the managed pooler; a call inherits one connection for its transaction.
- Edge Functions use the **transaction pooler** on 6543 with prepared statements disabled.
- The portal and ops process use the **session pooler** on 5432 because direct connections are IPv6-only on the free tier.
- Migrations and `db dump` run from the host through the session pooler or the Supabase CLI.
- A function opens one client per invocation and closes it; the portal keeps one bounded pool for its lifetime.
- Batch jobs commit in chunks and never hold a transaction open across a network call.

### 13.15 Configuration, secrets, and environments

- **Config:** `supabase/config.toml` for the local stack; host services read a `0600` environment file through `systemd`'s `EnvironmentFile=`.
- **Secrets:** `supabase secrets set` holds function secrets (policy signing key); UnifiedPush needs no push provider credential, since each device carries its own distributor endpoint. The portal and ops read a root-owned `0600` env file loaded at start and never logged.
- **Client keys:** the Android app and portal use only the `anon` key plus a user session. `service_role` exists only inside Edge Functions and CI.
- **Required secrets (names only):** `DATABASE_URL`, `SUPABASE_URL`, `SUPABASE_ANON_KEY`, `SUPABASE_SERVICE_ROLE_KEY`, `POLICY_SIGNING_KEY_ID`, `POLICY_SIGNING_KEY_PKCS8`, `EMAIL_API_KEY`, `SESSION_SECRET`, `PORTAL_BASE_URL`, `BACKUP_TARGET`.
- **Environments:** local (`supabase start`), staging project, production project. Staging holds synthetic families only; production data is never copied down.
- **Migrations:** forward-only, reviewed SQL; `supabase db diff` drafts, a human reviews, `supabase db push` applies from CI, never at process start.
- **Feature flags:** rows in a `feature_flags` table read at request time, defaulting off, gated to staging first, and audited on change.
- **Drift control:** dashboard changes to auth, storage, or policies are not a source of truth; anything that matters is captured in a migration or `config.toml`.

### 13.16 Deployment topology

Local development:

```text
docker compose: postgres, api, worker, mailhog, minio (object storage), portal dev server
```

Production baseline:

```text
internet -> portal.<domain> -> reverse proxy -> portal (SSR, systemd)
Android  -> <project>.supabase.co/functions/v1/* -> Edge Functions
pg_cron  -> pg_net -> Edge Functions (aggregation, retention, alerts)
Edge Functions -> transaction pooler :6543 -> Postgres (free, 500 MB)
Edge Functions -> Storage (1 GB), UnifiedPush distributors, email API
portal -> session pooler :5432 -> Postgres
ops    -> pg_dump -> off-site encrypted backups
```

Requirements:

- portal, api, and worker deploy from the same revision and share `server/shared/`, so an authorization change cannot diverge;
- migrations run as an explicit deploy step via `supabase db push`, never on function cold start;
- zero-downtime migrations follow expand/contract: add nullable column → backfill → dual-write → switch reads → drop old;
- health checks distinguish liveness from readiness;
- connection pooling is sized to the database, not to the replica count times a default;
- the portal reads Postgres through a pooled connection instead of calling its own HTTP API, removing a hop and a second authorization surface;
- backups are encrypted, tested by restore, and their restore time is recorded.

### 13.17 Observability and SLOs

| Signal | Target | Alert |
|---|---|---|
| API availability | 99.9% monthly | 5xx > 1% for 10 min |
| API latency p95 (read) | < 300 ms | p95 > 600 ms for 15 min |
| API latency p95 (ingest) | < 500 ms | p95 > 1 s for 15 min |
| Policy publish to device fetch | p95 < 60 s | > 5 min for any device |
| Device ack after fetch | p95 < 2 min | queue depth > threshold |
| Aggregation freshness | < 30 min | lag > 2 h |
| Export completion | < 10 min for 30-day scope | > 30 min |
| Retention sweep completion | daily | missed run |
| Scheduled job liveness | every cadence | three cadences without a success (`JOB_STALE`) |
| Supabase database size | < 75% of 500 MB | above 75% for 1 h (`STORAGE_PRESSURE`); 85% sheds archived history, 95% sheds harder |
| Project keepalive | daily success | 2 consecutive failures |
| Portal TTFB | < 800 ms p75 | regression > 20% |
| Portal render errors | < 0.1% of requests | any 5xx burst |
| Error budget burn | tracked | fast burn > 14.4x in 1 h |

Logging rules: structured JSON, request id, route template (not raw path with ids), status, duration, principal type, and family pseudonym. Never log tokens, cookies, event payloads, notification text, coordinates, media URLs, or full policy bodies.

Metrics are labeled by route class and result, not by family, to avoid cardinality explosion. Traces sample ingest and policy publish at 100% in staging and a bounded rate in production.

Alerts route to an on-call owner with a runbook link. Each alert names the user-visible symptom, not just the metric.

### 13.20 Capacity and performance budgets

Measured on PostgreSQL 17.11 with the §13.2 schema and §19.4 retention (100 synthetic
devices, `pg_total_relation_size`): **11.2 MB per device**, linear with device count. Full
measurements in §19.4.

| Dimension | Value | Basis |
|---|---|---|
| Database ceiling | **~47 devices at 500 MB**; alarm at ~33 | measured (§19.4) |
| Devices per family | 1–4 | product assumption |
| Buffered events per device | 2,000 rows / 72 h | retention decision, enforced by `job_offload_excess_v1` |
| Usage buckets per device | 40 packages × 90 days = 3,600 rows | measurement input |
| Embeddings per device | 2,000 vectors (768-dim `halfvec`) + HNSW | measurement input |
| Ingest sustained | 50 events/s | batch insert on a single Postgres |
| Report query | ≤ 300 ms p95 over 30 days | precomputed summaries only |
| Publish burst | 47 devices in 60 s | fan-out queue with backpressure |

Sensitivity, computed from the per-table split rather than guessed:

| Tracked packages per device | Usage-bucket cost | Total per device | Devices at 500 MB |
|---:|---:|---:|---:|
| 20 | 0.61 MB | 10.6 MB | ~49 |
| 40 (measured) | 1.21 MB | 11.2 MB | ~47 |
| 80 | 2.42 MB | 12.4 MB | ~42 |
| 200 | 6.05 MB | 16.0 MB | ~33 |

`usage_buckets` is only 11% of storage; the per-event **embedding** is 71.5%, and it does not
scale with packages at all. Capping embeddings or dropping the HNSW index moves the ceiling
far more than the tracked-package count does — the opposite of what this table was written to
show, which is the correction in §19.4.

Partition `device_events` by month only if a paid plan ever makes raw history large; at 2,000 rows per device even a hundred devices stays near 200k rows, and partitioning would be premature.

**Free-tier budget.** The free tier is the production target (§19.4): no raw event history on the server, a 72-hour/2,000-row buffer, and derived state only. **~47 devices at 500 MB** is the measured ceiling — enough for a household, not for a user base. Beyond it the options are a paid plan, a second project, or one of the embedding levers in §19.4; none of them is decided here.
