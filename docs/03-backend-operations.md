# Backend operations: exports, deletion, jobs, tests, packages

> Part of the Phone Diary specification. Index: [README](../README.md) · §13.12, §13.13, §13.14, §13.18, §13.19, §13.22

### 13.12 Exports

An export is an asynchronous job that produces a manifest plus data files:

```text
export-<id>/
├── manifest.json        # scope, schema versions, row counts, timestamps, checksums
├── events.jsonl
├── usage.csv
├── devices.json
├── policies.json
└── audit.jsonl
```

Rules:

- scope is explicit; the API rejects an empty or unbounded scope;
- exports are built by an Edge Function while they stay under one invocation's limits, and handed to the host `ops` process when they exceed memory or wall clock;
- Class C/D data requires step-up and is off by default in the export form;
- the archive is encrypted with a user-supplied passphrase (AES-256-GCM) or an age recipient key; the passphrase is never stored;
- the download URL is short-lived (default 15 minutes), single-use where possible, and not logged;
- the job records row counts and a SHA-256 of each file;
- expired exports are deleted from object storage by the retention worker, with the deletion audited;
- large exports stream to object storage rather than buffering in memory;
- a failed export never leaves a partially downloadable archive.

### 13.13 Deletion workflow

```text
requested -> authorized -> ingestion_paused -> device_notified
  -> local_deletion_pending (if device offline)
  -> server_rows_deleted -> objects_deleted -> backups_pending
  -> completed | partially_completed
```

Implementation requirements:

- stop new ingest for the scope before deleting, so the job does not chase a moving target;
- delete in bounded batches with progress recorded, never one unbounded transaction;
- delete derived rows (summaries, indexes, materialized views) in the same job;
- object storage deletion covers all versions and in-progress multipart uploads;
- backups have a documented maximum lag and the receipt states it;
- the receipt contains counts and timestamps only, never deleted content;
- a device that is offline at request time keeps a signed pending deletion command and executes it on next contact;
- partial completion is reported honestly with the outstanding scope.

### 13.14 Background jobs

| Job | Trigger | Interval | Idempotency |
|---|---|---|---|
| Policy fanout | publish | event-driven | `(policy_id, revision, device_id)` |
| Command delivery retry | command queued | 1 min backoff ladder | `(command_id, attempt)` |
| Aggregation | schedule + ingest threshold | 15 min | `(device_id, local_date, version)` |
| Stale device detector | schedule | 10 min | `(family_id, 'DEVICE_SILENT:<device>')`, one open row |
| Alert generation | stays with the detector and the breaker | — | `(dedupe_key)` partial unique on the open state |
| Retention sweep | schedule | twice an hour (`7,37`) | row deadline, then the per-device row budget |
| Storage circuit breaker | schedule | twice an hour (`13,43`) | `(dedupe_key = 'STORAGE_PRESSURE')`, severity escalates in place |
| Job liveness | schedule | quarter-hourly (`5,20,35,50`) | `(dedupe_key = 'JOB_STALE:<job>')` |
| Export processor | export queued | continuous | `export_id` |
| Deletion processor | deletion queued | continuous | `deletion_id` |
| Backup verification | schedule | daily | `(backup_id, date)` |
| Key rotation check | schedule | daily | `(key_id, date)` |

Execution mapping:

- `pg_cron` runs `job_*` functions directly as SQL: no HTTP, no cron secret, no cold start.
- Each invocation claims a bounded batch from `jobs` with `select ... for update skip locked`, processes it, and returns counts.
- A chunk that cannot finish writes a cursor and returns; the next tick resumes it.
- `jobs` rows provide leases, attempt counts, and visibility; `pg_cron` provides only the tick.
- Missed runs are detected by comparing `last_success_at` against the expected cadence and alerting — `job_runs` holds that `last_success_at` for the cron-owned jobs, `job_check_job_liveness_v1` compares it against `cadence * 3`, and a `JOB_STALE` operator alert is the result. Retention, heartbeats and storage run through `job_run_v1()`, which records success *and* failure (the failure path commits the row, states a warning and returns the error rather than re-raising, because an exception would roll the record back with the work).
- Backups and oversized exports run on the host, because neither fits a function.
- `pg_net` is used only for outbound email and keepalive checks, never to call our own functions.

Job infrastructure requirements:

- a `jobs` table with `state`, `attempts`, `run_after`, `locked_by`, `locked_until`, and `last_error_code`;
- `select ... for update skip locked` for claiming work, so multiple workers are safe;
- exponential backoff with jitter and a maximum attempt count;
- a dead-letter state with an operator-visible count and an alert threshold;
- every job logs a stable correlation id and never logs payload content;
- workers expose a heartbeat so a stalled worker is visible rather than silently idle.

#### Where alerts land

Two tables, deliberately not one, because the audiences and the access rules differ:

| Table | Audience | Written by | Read by |
|---|---|---|---|
| `alerts` | a parent | `job_check_device_heartbeats_v1()` (definer) | the family (`is_family_member` RLS), acknowledged through `rpc_ack_alert_v1` |
| `ops_alerts` | the operator | the storage breaker and the liveness check (definer) | `service_role` only; no grant to `anon` or `authenticated` |

Both deduplicate on a partial unique index over the non-resolved state, so a week of
silence or a week above 75% is one row whose evidence is refreshed, not a queue of rows to
scroll past. Neither carries content: evidence is counts, bytes, timestamps and the job
name. A family alert resolves itself when the phone speaks again; an operator alert
resolves itself when the condition clears.

`tools/ops/status.sh` is the read path an operator has today — one read-only transaction
that prints the database's share of the budget, open operator alerts, each job's last
success and cadence, and any open family alert. It needs `DATABASE_URL` in the
environment (the session pooler) and never writes.

#### Observability: one log stream, two loopback endpoints, one watchdog

The deployment has no APM vendor and no third-party collector. Three pieces cover what an
operator needs, and each is loopback-bound or host-local:

| Piece | Where | What it may contain |
|---|---|---|
| request logger | NDJSON on stdout → journald | an allow-list of fields: route **class**, status **class**, duration, a UUIDv7 `request_id`, a principal class. Unknown fields are **dropped**, and free text is redacted for JWTs, tokens, e-mail addresses, coordinates and long opaque blobs |
| `/metrics` | `127.0.0.1:8090`, OpenMetrics | bounded-cardinality series: requests by route class × status class, duration histogram, storage band (four series), backup age/result, jobs late, ops snapshot age |
| `phone-diary-alerts.timer` | host, every 60 s | hysteresis, quiet hours and notification; `--dry-run` and `--simulate` for drills |

Why this shape, and not the obvious one:

- **A log record is built from a list, not filtered from a payload.** Notification text,
  screen text, a diary line and a Wi-Fi password have no field to travel in, so a careless
  caller cannot log one. `portal/test/pii-log-linter.test.mjs` injects all four kinds of
  secret into every field name it knows and a few it does not, with a negative control
  that proves the scanner can fail.
- **A metric label is a route class, never a path.** A path carries a family or device id
  and a query string carries an e-mail address; both are identifiers in a time series. The
  class comes from a closed table in `portal/src/lib/metrics.js`, so the series count is a
  constant however many households a deployment serves.
- **Both endpoints refuse forwarded requests, not just Cloudflare's.** A tunnel connection
  arrives from loopback, so `CF-Connecting-IP` disqualifies it — and so do `X-Forwarded-For`,
  `X-Real-IP` and `Forwarded`, because a proxy that is not Cloudflare leaves the peer address
  as loopback and forgets to add Cloudflare's header. `portal/test/metrics-route.test.mjs`
  mounts the real handlers and asserts the 404.
- **The portal holds no service-role key.** The watchdog reads `job_runs`, `ops_alerts` and
  `devices.info` with the key and writes `/var/lib/phone-diary/ops-status.json` (0640);
  `/metrics` serves that file. Widening those grants so a scrape endpoint could read them
  would put operator state behind the credential every phone uses.
- **The p95 the SLO is about is computed from the histogram**, not from a gauge the process
  maintains: `tools/ops/alerts.mjs` sums the buckets across route classes and takes the first
  boundary covering 95% of observations. Keeping every sample in memory to compute an exact
  quantile would make the monitoring process the thing that falls over.
- **journald is capped** at 200 MB / 14 days by `deploy/journald/50-phone-diary-caps.conf`.
  The last time this host filled its root filesystem, journald fell back to volatile storage
  and every unit looked silent; a cap is the other half of keeping that from recurring.

The alert catalogue, the quiet-hours rule (21:00–07:00 Pacific, with the Device Owner P0
bypassing it), the drills and the seven incident runbooks are in
[docs/14-incident-runbooks.md](14-incident-runbooks.md).

### 13.18 Backend and portal test plan

| Layer | Tests | Evidence |
|---|---|---|
| Unit | policy validation, conflict resolution, schedule/DST, canonicalization, completeness math, authorization helpers | coverage report |
| Contract | PostgREST view shapes, Edge Function request/response schemas, schema version acceptance window | generated-type diff on every PR |
| Integration | real Postgres, migrations up/down, idempotent ingest, partial batch, RLS enforcement | containerized test run |
| Security | authorization matrix per role, cross-family isolation, replay, token rotation, signed-URL expiry, rate limits, CSP headers | security suite report |
| Load | 10k devices, ingest sustained, report query p95, publish fanout burst | load report with plans |
| Failure injection | database failover, object storage outage, worker crash mid-job, FCM outage | chaos notes |
| Portal e2e | sign-in, invite, enroll, publish policy, view report, export, delete, plus a JavaScript-disabled pass | Playwright traces and HTML snapshots |
| Portal accessibility | axe plus manual keyboard and screen-reader pass on policy editor and reports | a11y report |
| Visual | key screens at 360/768/1280, light/dark, 200% zoom | snapshot diffs |
| Backup | restore to a scratch database and verify row counts | restore report |

No backend feature is "done" from unit tests alone: the authorization matrix, a real-Postgres integration test, and one end-to-end portal path are the minimum evidence.

### 13.19 Backend and portal work packages

| ID | Package | Depends on |
|---|---|---|
| `B0.1` | Data-plane spike: RLS, session pooler, Auth flows, dump/restore | §13.1 |
| `B0.2` | Schema and migration baseline | B0.1 |
| `B0.3` | Tenancy and RLS harness with isolation tests | B0.2 |
| `B1.1` | Auth, sessions, step-up, rate limits | B0.3 |
| `B1.2` | Family, membership, invite flows | B1.1 |
| `B1.3` | Device enrollment and key registry | B1.2 |
| `B2.1` | Policy draft/validate/preview/publish | B1.3 |
| `B2.2` | Canonicalization and signing | B2.1 |
| `B2.3` | Fanout and command delivery with acks | B2.2 |
| `B3.1` | Event and usage ingest with quotas | B1.3 |
| `B3.2` | Rejection taxonomy and dead-letter | B3.1 |
| `B3.3` | Aggregation and daily summaries | B3.1 |
| `B4.1` | Reports API with completeness and provenance | B3.3 |
| `B4.2` | Audit log and family-visible reads | B1.2 |
| `B5.1` | Portal service: SSR shell, session middleware, CSRF, CSP, route protection | B1.1 |
| `B5.2` | Overview and device detail | B5.1, B4.1 |
| `B5.3` | Policy editor with validation and preview | B5.1, B2.1 |
| `B5.4` | Requests, reports, people, audit screens | B5.2 |
| `B6.1` | Exports with encryption and expiry | B4.1 |
| `B6.2` | Deletion workflow and receipts | B3.1 |
| `B6.3` | Retention and object lifecycle | B3.1 |
| `B7.1` | Jobs framework, leases, dead-letter | B1.1 |
| `B7.2` | Observability, SLOs, dashboards, alerts | B7.1 |
| `B7.3` | Backup/restore drills and runbooks | B7.1 |
| `B8.1` | Load, security, and accessibility gates | all |
| `B8.2` | Staging parity and release checklist | B8.1 |

### 13.22 Additional documentation artifacts

```text
docs/
├── BACKEND_ARCHITECTURE.md
├── DATA_MODEL.md
├── API_GUIDE.md
├── POLICY_PUBLISHING.md
├── INGEST_PROTOCOL.md
├── AGGREGATION_DEFINITIONS.md
├── PORTAL_UX_SPEC.md
├── EDGE_PORTAL.md
├── PORTAL_ACCESSIBILITY.md
├── EXPORT_FORMAT.md
├── DELETION_RECEIPT.md
├── JOBS_AND_SCHEDULES.md
├── SLO_AND_ALERTING.md
└── DEPLOYMENT.md
```

Each document names its verified facts, assumptions, and blocking decisions. The API guide is generated from the committed OpenAPI artifact; the data model document is generated from migrations and reviewed by hand, so drift is visible in a diff.

## The local stack is not a network service (§13.18)

`supabase start` publishes Kong (54321), Postgres (54322), Studio (54323), Mailpit
(54324) and pgMeta on **0.0.0.0** through docker-proxy, and Studio/pgMeta have no
authentication. On a laptop that is untidy; on a host with a routable address it is
an open door to every family's data.

`deploy/systemd/pd-stack-firewall.service` installs the rules that keep it local:

```
INPUT -i lo                                   ACCEPT
INPUT -p tcp --dport 54321                    DROP
INPUT -p tcp -m multiport --dports 54322:54329 DROP    (also ip6tables)
```

Two things learnt by measuring rather than assuming:

- **Loopback is the phone's path too.** The Waydroid test device reaches
  `192.168.240.1:54321`, but its packets arrive on `lo`, not `waydroid0` — the
  destination is a local address. Packet counters proved it: the interface rule
  matched 0 packets while `lo` matched thousands. An interface-scoped rule looked
  prudent and did nothing.
- **IPv6 must be blocked separately.** docker-proxy also binds `[::]`, which accepts
  IPv4-mapped connections, so a v4-only rule leaves a bypass.

Verifying from the host proves nothing: traffic to a local address traverses `lo`,
which is deliberately allowed. The check that counts runs from another machine —
`curl -m 3 http://<host>:54321/auth/v1/health` should time out.

## Journald written only to volatile storage (§13.14)

On this host, after the root filesystem filled on 2026-11-23, `systemd-journald` stopped
writing to `/var/log/journal/<machine-id>/` and fell back to `/run/log/journal` without a
visible error. `journalctl` reads `/var/log` by default, so **every unit looked silent**:
the F-Droid watcher's 15-second heartbeat, the portal's restarts, and a probe written
seconds earlier all appeared absent. The watcher itself was healthy the whole time — its
poll thread was cycling normally, and a unit restarted "active" while producing no log
lines.

Consequences and how not to be fooled:

- **A silent unit is not necessarily a broken unit.** Check the process before the log:
  `systemctl show -p MainPID --value <unit>`, then `/proc/<pid>/task/*/wchan` — a `poll`
  thread in `hrtimer_nanosleep` is running its loop.
- **Read the runtime journal explicitly** until the next reboot:
  `journalctl -D /run/log/journal -u <unit>`, or `-D /run/log/journal -t <tag>`.
- **The fix that will take effect at boot** is already in place:
  `/etc/systemd/journald.conf.d/50-persistent.conf` sets `Storage=persistent`. Restarts,
  a fresh machine-id directory, and `SIGUSR2` rotation did **not** move the daemon back
  to `/var/log` in the running boot; the durable check is after a reboot —
  `ls -l /var/log/journal/$(cat /etc/machine-id)/` should show fresh `.journal` files and
  `journalctl -n 1` should show the current minute.
- **Anything monitoring logs is blind until then.** Prefer file-based evidence (repository
  index mtimes, `/proc` state, HTTP assertions) for verification rather than "the journal
  shows nothing", which is exactly the sentence that hid a five-day stall before.

Old journal files were preserved as
`/var/log/journal/edc4f15e2c3847719acf39830e6c22b4.bak-20261123-0116`, not deleted.

## Schema evolution and disaster recovery (§13.23)

Two things a deployment keeps only by practice: the ability to change the schema
without breaking the phones that have not updated, and the ability to come back
from a lost host. Both are enforced rather than described.

**Expand and contract.** `supabase/migrations/*.sql` may add, but not remove,
while any enrolled APK still sends the old shape. `tools/migrate/policy.py`
enforces that by reading the chain and failing on `drop column`, `rename`,
`alter … type`, `set not null` and a drop of a table, function, type or view —
unless the migration declares the second half of a two-phase change:

```sql
-- pd-contract: 20261209130000 devices.legacy replaced by devices.modern; every
-- phone on 0.31 reported the new column before this ran.
alter table devices drop column legacy;
```

The marker names the migration that added the replacement, and the checker
verifies it exists and comes earlier. `set not null` takes `-- pd-backfill:`
instead, because a not-null column is safe only once every row has a value.
`supabase/migrations/.expand-contract-baseline` lists the pre-policy exceptions
with their reason and a count, so a second break in an old file still fails, and
a baseline line whose finding is gone also fails — a rule that quietly stopped
applying is worse than a noisy one. pgTAP `66` is the runtime half: it calls the
sync surface the way the oldest supported build calls it (no `schema_version`,
no optional arguments) and asserts each call still runs and still stores the
right defaults, with a control proving the assertion can fail.

**Portability.** `docs/ops/postgres-portability-runbook.md` maps every
platform-provided seam — `auth.uid()`, `auth.users`, the API roles, pg_cron,
pg_net, Vault, pgvector, PostgREST, GoTrue and the Edge Functions — to its
self-hosted replacement, and `tools/migrate/portability.py --strict` fails when
the code uses a seam the runbook does not name. `tools/migrate/run.sh` is the
proof that the schema itself is portable: it applies the whole chain, then the
whole pgTAP suite, to a stock PostgreSQL 17 built from
`tools/migrate/Dockerfile` (pgvector and pgTAP, nothing Supabase). Platform-only
assertions — `cron.job`, Vault-specific skip reasons — report a skip with a
reason on that server instead of failing it.

**Disaster recovery.** Nightly, `tools/backup/run-backup.sh` writes an encrypted
`pg_dump`; `tools/backup/backup-secrets.sh` writes the other half — the Ed25519
policy-signing private key, the break-glass KEK and the deletion-receipt key —
from the operator's vault, also encrypted with the same age recipient. Quarterly,
`tools/backup/dr-drill.sh` decrypts the newest of each into a throwaway
container and proves the result is usable: counts match the live source, every
family's audit chain verifies with zero broken links, RLS is probed as a real
parent so the other family's phones stay invisible, the vault key is checked
against the active row in `signing_keys` and made to sign, a stored break-glass
seed is opened with the KEK, and (with `DRILL_PORTAL=1`) the portal serves a page
against the restored database. The whole run is measured against `RTO_SECONDS`
(default 1800); passing the ceiling fails the drill. With `DRILL_START_API=1` the
drill starts PostgREST against the restored database itself, so the portal stage
needs no separately built stack.

`--dry-run` validates the configuration and prints the plan without starting a
container, so a missing artifact is found before the restore rather than after
it. Both scripts take their configuration from `BACKUP_ENV`
(`/etc/phone-diary/backup.env`, mode 0600) and never from arguments, so an
identity path cannot end up in shell history.

The nightly dump does not run inside the database container (R3-02). It uses the
host's own `pg_dump` against `127.0.0.1:54322` as `backup_reader` — a `nologin`
role that keeps `BYPASSRLS` (a dump that honours RLS is not a backup) and holds
no write privilege — and the password lives in a `0600` `.pgpass`
(`/etc/phone-diary/pgpass`, `PGPASSFILE`). The unit therefore needs no
`docker.sock` (root on the host) and never carries `PGPASSWORD` in its
environment. `run-backup.sh` refuses to run with a non-loopback `PGHOST`, with
`PGPASSWORD` set, with a superuser role (unless `BACKUP_ALLOW_SUPERUSER=1` is
said out loud for a one-off recovery), and with a `.pgpass` that is not `0600`.
