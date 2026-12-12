# Moving off hosted Supabase

The free tier is a 500 MB budget, and the plan is to stay inside it. This
document exists for the day the budget stops being enough: what has to be
replaced, what does not, and the order to do it in without asking a single
family to re-enroll a phone.

Three claims are worth stating up front, because they decide the shape of the
move:

1. **The schema is already portable.** `supabase/migrations/*.sql` applies to a
   stock PostgreSQL 17 with the pgvector extension, in order, from the first
   migration to the last. The first migration creates the `auth` schema, the
   `anon`/`authenticated`/`service_role` roles and the `auth.uid()` /
   `auth.jwt()` functions when the platform has not already provided them. That
   is not a promise in a document; `tools/migrate/run.sh` is the same code path
   and it is exercised on every CI run.
2. **The data moves with `pg_dump`, not with an export tool.** Everything the
   portal reads lives in `public`, and the audit chain is inside it, so a
   restore is verifiable (`tools/backup/verify-restore.sh` compares counts, and
   the DR drill in `tools/backup/dr-drill.sh` verifies the chain itself).
3. **The one thing that does not move by itself is the hostname.** The Android
   build compiles `-PpdSupabaseUrl` into `DiaryEnvironment`; a phone that is
   already paired will keep calling the URL it was built with. See
   [What is compiled into the phone](#what-is-compiled-into-the-phone).

## The seams

Everything the platform supplies is listed here, with the replacement. The list
is not maintained by hand: `python3 tools/migrate/portability.py --strict` scans
the migrations, the Edge Functions and the portal, and fails when the code uses
a seam this document does not name.

<!-- Each marker below is read by tools/migrate/portability.py. Removing one
     fails the gate; adding a seam to the scanner without documenting it fails
     the gate too. -->

| Seam | Where it is used | Replace with |
| :-- | :-- | :-- |
| `seam:auth-uid` | `auth.uid()` (30 call sites) and `auth.jwt()` (2) throughout RLS policies and RPC guards | The same two functions, defined as `current_setting('request.jwt.claims', true)` accessors. PostgREST sets that GUC per request from the JWT; a portal-owned API sets it from the session instead. Nothing in the policies changes. |
| `seam:auth-users` | `auth.users` in four migrations and the pgTAP fixtures | A `users` table in `public`, written by the portal's sign-in. The FK from `public.users.id` stays; only the parent table moves. |
| `seam:api-roles` | `anon`, `authenticated`, `service_role` in grants and policies (216 references) | The first migration already creates all three as `NOLOGIN` roles when they are absent, so no change is required. Keep the `app_owner` split: API roles never own objects, which is what keeps RLS applying. |
| `seam:pg-cron` | `cron.schedule` / `cron.unschedule` for six jobs | systemd timers calling the same `job_*_v1()` functions through `psql`. The job bodies do not change; only the clock does. |
| `seam:pg-net` | `net.http_post` in `job_flush_push_v1` | The same timer calls the portal endpoint with `curl`, or the portal calls its own push path. The function already returns a `skipped` result when pg_net is absent, so nothing fails loudly on a host without it. |
| `seam:pgvector` | `vector(768)` / `halfvec(768)` columns on `event_embeddings` and `archived_device_events` (6 references) | The pgvector extension. Install it from the distribution (`postgresql-17-pgvector`) or use the `pgvector/pgvector:pg17` image. This is the one extension a stock image does not have; `tools/migrate/run.sh` defaults to an image that does. |
| `seam:vault-secrets` | `vault.decrypted_secrets` for `pd_functions_url` and `pd_service_role_key` | Two rows in an owner-only settings table, or database-level `ALTER DATABASE … SET`. The flush job already guards on `to_regclass('vault.decrypted_secrets')` and reports `skipped: vault_unavailable`. |
| `seam:postgrest-rpc` | `client.rpc("rpc_…_v1")` in the portal (41 calls) | PostgREST is open source and stays: run it as a container against the same database. If you would rather not, each call is one `SELECT public.rpc_…(…)` and the portal's client is the only thing that changes. |
| `seam:gotrue-auth` | `/auth/v1/token`, `/auth/v1/logout`, `/auth/v1/health` in the portal | Either self-host GoTrue (it is the same container the local stack runs) or move sign-in into the portal. The portal already keeps server-side sessions in `portal_sessions`, so the second option removes a service rather than adding one. Magic links are the only feature that needs a mailer either way. |
| `seam:edge-functions` | `/functions/v1/sign-policy` and `/functions/v1/notify-push` | Plain portal routes. The signing key moves to the portal host; `sign-policy` returns the same signed body, and `rpc_sneakernet_policy_v1` already returns `body::text` so the bytes are not re-serialised. |
| `seam:storage-objects` | `/storage/v1/object/sign/…` for the private `media` bucket, called only by the audited playback route | The same two calls (`createSignedUrl`, then a redirect) over any S3-compatible bucket (MinIO on the same host, or the object store of whatever provider replaces Supabase). If there is no object store at all, the portal streams the object itself through the route that already writes `READ_SENSITIVE_DATA`, so the category stays the same and only the transport moves. Nothing in the database names a provider. |

## What is compiled into the phone

The APK is built with `-PpdSupabaseUrl` and `-PpdAnonKey`, installed into
`DiaryEnvironment` at process start, and every sync call goes to
`<that URL>/rest/v1/rpc/…`. A phone that is already paired does not re-read
this from the server. That means an exit has two shapes:

- **Keep the name (recommended).** Serve the new backend at the same hostname
  the phones were built with (`api.<your-domain>`), by repointing DNS at cutover.
  Nothing on the phone changes, and this is the option the "no factory reset"
  claim depends on. If the hosted project's `*.supabase.co` name is what the
  fleet was built with, that name cannot be reused — so a fleet built that way
  needs the next APK to be built against your own hostname, shipped and adopted
  **before** the move. An APK update is not a re-enrollment: the device key,
  the pairing and the diary all survive it.
- **Ship a new APK.** A build with a new URL pairs no differently, but every
  phone has to install it before the old host can be switched off. Practically
  this means the release has to be adopted first, which is the same requirement
  as above with more waiting.

The anon key is compiled in for the same reason. It is a public key by design —
RLS is what protects the data — but the new deployment's key must reach the
phones the same way the URL does.

## Scheduling: six jobs, one clock

| pg_cron job | Cadence | systemd timer replacement |
| :-- | :-- | :-- |
| `pd_retention` | every 6 h | `phone-diary-job@retention.timer` → `select public.job_retention_v1()` |
| `pd_job_liveness` | every 15 min | `…@liveness.timer` → `select public.job_check_job_liveness_v1()` |
| `pd_heartbeats` | every 15 min | `…@heartbeats.timer` → `select public.job_check_device_heartbeats_v1()` |
| `pd_storage` | every 30 min | `…@storage.timer` → `select public.job_storage_v1()` |
| `pd_flush_push` | every minute | `…@flush-push.timer` → `select public.job_flush_push_v1()` |
| `pd_deletions` | every 5 min | `…@deletions.timer` → `select public.job_process_deletions_v1()` |

Every one of these writes its own run into `job_runs`, so the watchdog
(`tools/ops/alerts.mjs`) raises `JOB_STALE` after three missed cadences on
whichever clock is in use. Moving from pg_cron to systemd does not lose the
alarm — it is the same row.

## Settings a new host has to be given

These are read with `current_setting('app.…')` and are **not** in the dump
(`ALTER DATABASE … SET` is per-cluster). Set them on the new database before
the portal is pointed at it:

| Setting | What it does | If it is missing |
| :-- | :-- | :-- |
| `app.breakglass_kek` | wraps the break-glass seeds | break-glass refuses rather than storing anything unsealed |
| `app.deletion_receipt_key` | signs family-deletion receipts | deletion requests are refused; a stored receipt answers 503 |
| `app.attestation_secret` | signs attestation tokens | `/attest` answers 503 and phones enroll unattested |
| `app.storage_budget_bytes` | the 500 MB circuit breaker (default 524288000) | defaults to the free-tier budget; set it to the new volume's |
| `app.hourly_event_budget`, `app.device_silent_after_seconds`, `app.device_silent_low_battery_pct`, `app.archive_shed_days`, `app.archive_critical_days`, `app.attestation_required` | tuning knobs with safe defaults | defaults apply |
| `grant usage on schema extensions to anon, authenticated, service_role` (and `execute`/`select` on its objects) | pgcrypto and pgTAP live in `extensions`, and API-role calls into them are how the tests and some functions run | a hosted project grants this as a platform default; a bare server does not, so it is a deployment step. `tools/migrate/run.sh` grants it for the test connection and nothing else. |

The Ed25519 signing key is the one secret that is not in the database at all:
`signing_keys` holds the public half and the private half lives in
`supabase/functions/.env.local` (`POLICY_SIGNING_KEY_PKCS8`) or the deployment's
equivalent. Move it with the database, or keep signing policies on the old host
until the fleet has the new key — a policy signed by an unregistered key is
refused by every phone, which is the correct failure but an outage.

## The move, in order

Each phase ends with a check that fails loudly rather than a step that is
believed to have worked.

**0. Rehearse.** Restore the newest backup into a throwaway container and run
the full drill: `tools/backup/dr-drill.sh`. It verifies counts, the audit chain,
RLS and the keys, and it is the same drill you are about to do for real.

**1. Build the new database.**

```sh
IMAGE=pgvector/pgvector:pg17     # or your own build with pgvector
./tools/migrate/run.sh           # applies every migration, then the pgTAP suite
```

`run.sh` applies the chain with `psql -v ON_ERROR_STOP=1`, one file at a time, on
a bare PostgreSQL. If it is green, the schema does not depend on the platform.

**2. Load the data.** `pg_restore` from the newest encrypted dump
(`tools/backup/dr-drill.sh` shows the exact flags). Create the application roles
first — `anon`, `authenticated`, `service_role`, `app_owner` — because the dump's
policies and grants name them; `--no-owner` keeps object ownership with the
restoring role, and privileges are restored rather than skipped, because the
grant floor is part of what makes the deployment work. Verify with the chain, not
with a row count alone:

```sql
select count(*) from public.families f
where (public.verify_audit_chain(f.id) ->> 'broken')::int <> 0;   -- must be 0
```

**3. Set the settings** from the table above, and register the signing key's
public half in `signing_keys` (or restore the table as-is if the key did not
change).

**4. Stand up the API.** PostgREST + (GoTrue or portal-owned sign-in), with the
same JWT secret if GoTrue stays, so existing tokens remain valid until they
expire. Check `/health` on the portal before anything else: it probes
`/auth/v1/health`, which is the first thing to be misconfigured.

**5. Freeze writes.** Stop the timers on the old host and put the portal in
maintenance. The phones keep queueing locally — the diary is on the device, so a
phone that cannot reach the server loses nothing but latency.

**6. Final delta.** Dump, restore, and verify again (counts + chain). Anything
written between step 2 and the freeze is in this delta.

**7. Cut over.** Repoint DNS (or the portal's `SUPABASE_URL`) at the new host.
Watch `GET /metrics` on the new host and the SLO watchdog for one cadence
(15 minutes).

**8. Unfreeze.** Start the timers. Confirm in `job_runs` that each of the six ran
once, and that `devices.last_seen_at` is moving for more than one phone.

**9. Keep the old host read-only for a week.** It is the rollback.

## Rollback

The reverse of step 7: repoint DNS/`SUPABASE_URL` at the old host and restart its
timers. This is safe only while the old host is still writable or freshly
restored; after a week of writes on the new host, rolling back means restoring
the new dump onto the old host, which is the same procedure in the other
direction. Phones never notice either way: they retry, and the queue is local.

## Proving it before you need it

| Check | Command | What it proves |
| :-- | :-- | :-- |
| Schema portability | `./tools/migrate/run.sh` | every migration applies to a stock PostgreSQL with pgvector, and the pgTAP suite passes on it |
| Seam inventory | `python3 tools/migrate/portability.py --strict` | every platform seam in the code has a documented replacement here |
| Restore | `tools/backup/verify-restore.sh` | the newest encrypted dump restores, with matching counts |
| Full drill | `tools/backup/dr-drill.sh` | restore + audit chain + RLS + keys + portal boot, inside the RTO |
| Migration discipline | `python3 tools/migrate/policy.py --check` | no migration removes something an older APK still uses, unless it says so and names the expansion |

The quarterly drill is the one that matters: an untested backup is a belief, and
a runbook that has never been executed is a hypothesis.
