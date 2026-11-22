# Supabase project record

## Hosted project

| Field | Value |
|---|---|
| Name | `phone-diary` |
| Ref | `raqtetzymzzqskhukgzp` |
| Region | `us-west-1` |
| Plan | Free ($0/month) |
| API URL | `https://raqtetzymzzqskhukgzp.supabase.co` |
| Organization | `dmmvrnkzfqbdjsrjyudl` (`freyajeffers`) |
| Created | 2026-11-21 |

The project was created after pausing `freyajeffers's Project` (`qtdxygdyvixedwcseokj`) to free a free-tier slot. That project is paused, not deleted; its data remains.

## Credentials

- The **publishable/anon key** is designed to ship in the client. Retrieve it from the dashboard or `get_publishable_keys`; it is deliberately not committed here.
- The **`service_role` key never leaves the server.** It belongs in the host environment file (§13.15) and CI secrets, never in the Android app or portal bundle.
- The database password is not stored in this repository and is not needed for normal operation: migrations run through the MCP tooling, and the portal connects with the pooler credentials held in the host environment.

## Migrations applied

| Version | File |
|---|---|
| 20261122001346 | `20261122001346_extensions_and_roles.sql` |
| 20261122001357 | `20261122001357_identity.sql` |
| 20261122001405 | `20261122001405_devices.sql` |
| 20261122001514 | `20261122001514_default_privileges.sql` |
| 20261122015555 | `20261122015555_audit_chain.sql` |
| 20261122015557 | `20261122015557_policy.sql` |
| 20261122020130 | `20261122020130_ingest.sql` |
| 20261122021442 | `20261122021442_commands.sql` |
| 20261122021850 | `20261122021850_signing_keys.sql` |
| 20261122025014 | `20261122025014_onboarding.sql` |
| 20261122031108 | `20261122031108_push_endpoints.sql` |
| 20261122031519 | `20261122031519_push_dispatch.sql` |
| 20261122032217 | `20261122032217_scheduling.sql` |

Files carry the version the hosted project already recorded, so `supabase migration list` pairs local and remote one-to-one and `db push --dry-run` reports `upToDate`. New migrations are created with `supabase migration new`, which produces the same convention.

Source of truth is `supabase/migrations/`. The hosted history was originally applied through the MCP tool under its own timestamps; the files were then renamed to those versions, so the two histories now agree and the CLI is the normal path for new migrations.

## Verification performed on the hosted database

| Check | Result |
|---|---|
| Client write grants (`INSERT/UPDATE/DELETE/TRUNCATE/REFERENCES/TRIGGER` for `anon`, `authenticated`) | **0** |
| Tables without RLS | **0** of 18 |
| Non-SELECT policies | **0** |
| Table privileges held by `anon` | **0** |
| Cross-family read isolation (user A sees family A, not B) | 1 family, 1 device visible; 0 leaks |
| Write attempt as `authenticated` | rejected `42501: permission denied for table devices` |
| Newly created table grants to API roles | `NONE` after 0004 |
| RPC functions exposed | 21 — policy (validate, canonical, publish, fetch, ack), ingest (events, usage, heartbeat, sync), commands (issue, cancel, fetch, ack), signing key, onboarding (create family, create/accept invite, pairing code, enroll device), push (register, unregister) |
| Service-role-only functions | 4 — `job_push_due_v1`, `job_push_outcome_v1`, `job_flush_push_v1`, `job_retention_v1` |
| Scheduled jobs | 2 — `pd_flush_push` (every minute), `pd_retention` (7,37 past the hour) |
| Local vs hosted schema | catalog fingerprint identical (`ef5d8ec3…`) |

## Platform finding worth remembering

Supabase's bootstrap installs **schema-scoped** default ACLs for role `postgres`, granting `anon` and `authenticated` the full `arwdDxtm` set:

```text
public |r| {postgres=arwdDxtm,anon=arwdDxtm,authenticated=arwdDxtm,service_role=arwdDxtm}
storage|r| {postgres=arwdDxtm,anon=arwdDxtm,authenticated=arwdDxtm,service_role=arwdDxtm}
```

So every new table in `public` was writable by API roles until an explicit `REVOKE`. Migrations 0002–0003 revoke per object, which is why the suite passed; `0004` closes the `public` default so future tables start closed, and a probe table now reports `NONE`.

Two things this taught us: the `storage` entry is Supabase's own for the Storage API and must be left alone, and there is no *global* default ACL for `postgres` — a global `REVOKE` was written, tested as a no-op, and deleted rather than left in history. Defaults for `supabase_admin` (dashboard-created objects) cannot be changed from a migration, so per-object revokes and the pgTAP gate remain the control.

## Local development (Supabase CLI)

The CLI runs the real stack — Postgres, Auth, REST, Studio — not a bare database, so `auth.users`, the API roles, and the default ACLs all match production.

```bash
npx supabase start                 # boots the stack, applies migrations
npx supabase db reset              # drop + re-apply migrations (+ seed.sql)
npx supabase test db               # pgTAP suite via pg_prove
npx supabase migration new <name>  # scaffold the next migration
npx supabase gen types typescript --local > /tmp/db.ts
```

Current state, `2026-11-22`:

```text
db reset  → applying 0001..0004 → Finished
test db   → 01_grants_and_rls.sql .. ok
            02_rls_isolation.sql ... ok
            Files=2, Tests=12, Result: PASS
```

Local stack ports: API `54321`, DB `54322`, Studio `54323`, Mailpit `54324`. Services excluded to keep the image footprint down: `studio,imgproxy,realtime,logflare,vector,storage-api`.

`config.toml` sets `auto_expose_new_tables = false` so the local stack matches this project's "no client writes" posture rather than Supabase's cloud default.

### Docker fallback

`tools/migrate/run.sh` applies the same migrations to a throwaway `postgres` container and runs the suite through `psql`. It needs no network and no CLI, which makes it the option for CI sandboxes or an offline host:

```bash
./tools/migrate/run.sh
IMG=firecrawl-nuq-postgres:latest ./tools/migrate/run.sh
```

The pgTAP files are written to work under `supabase test db`; the fallback runner exercises the same SQL through `psql`, so a failure surfaces either way.

## Linking the hosted project

**Status: blocked on credentials, not on configuration.** `supabase link` needs two secrets that were never exposed to this session and should not pass through chat:

| Secret | Where to get it |
|---|---|
| `SUPABASE_ACCESS_TOKEN` | `npx supabase login`, or Dashboard → Account → Access Tokens |
| `SUPABASE_DB_PASSWORD` | Dashboard → Settings → Database (reset it if it was never recorded) |

Once both are exported in your shell, linking is one command:

```bash
read -rs SUPABASE_ACCESS_TOKEN && export SUPABASE_ACCESS_TOKEN
read -rs SUPABASE_DB_PASSWORD  && export SUPABASE_DB_PASSWORD
./tools/link-project.sh
```

The helper passes the password through the environment and a quoted variable — it never echoes it, logs it, or writes it to disk. Afterwards:

```bash
npx supabase migration list      # local history vs remote
npx supabase db push --dry-run   # show what would change
```

`supabase/types/database.ts` is generated from the linked project and committed, so the portal and Android client code against the real schema rather than a hand-written guess. Regenerate after any migration:

```bash
npx supabase gen types typescript --linked > supabase/types/database.ts
```

New migrations go through the CLI (`supabase migration new` → `supabase db push`). The initial four were applied through the MCP tool before linking; their files were renamed to the versions it recorded, so the histories now match exactly and `db push --dry-run --remote` reports `upToDate`.

## Scheduling

Two `pg_cron` jobs make this a running system rather than a set of callable pieces:

| Job | Schedule | What it does |
|---|---|---|
| `pd_flush_push` | every minute | `job_flush_push_v1()` — posts to `notify-push` through `pg_net` when any device has a collectable command |
| `pd_retention` | `7,37 * * * *` | `job_retention_v1()` — applies the retention windows |

Retention works on four tables: `device_events` past their own 72 h expiry, terminal commands after 7 days, pairing codes a day past expiry, and invites a week past expiry. A queued command is never removed, and the flush skips its HTTP call entirely when nothing is pending, so an idle environment costs nothing.

**Production setup (not done yet).** The flush needs two Vault secrets, and the function must be deployed:

```sql
select vault.create_secret('https://<project-ref>.supabase.co/functions/v1', 'pd_functions_url');
select vault.create_secret('<service-role-key>', 'pd_service_role_key');
```

```bash
npx supabase functions deploy notify-push
```

Until those exist the job is a no-op that reports `not_configured` (with the pending count) rather than failing, so the schedule can be in place before the credentials are. Verified locally end to end: `job_flush_push_v1()` → `pg_net` → `notify-push` → delivery attempt → `job_push_outcome_v1`, with `cron.job_run_details` showing `succeeded`; on the hosted project the schedule is registered and firing every minute.

## Policy signing keys

Policy envelopes are signed with Ed25519 in the `sign-policy` Edge Function. Postgres has no Ed25519 primitive, which is why this is one of only two functions in the design (the other is `notify-fcm`, which needs OAuth2).

1. Generate a keypair: `tools/signing/generate-key.sh <key-id> [env-file]`. The private half (base64 PKCS#8) is written to `supabase/functions/.env.local` at mode 600 — gitignored — and the public half is printed as an INSERT.
2. Register the public half in `signing_keys`. At most one row may be `active`, so "the active key" is never ambiguous.
3. Deploy the private half with `supabase secrets set POLICY_SIGNING_KEY_ID=… POLICY_SIGNING_KEY_PKCS8=…`.
4. Call the function, then publish: it returns `{signature, key_id, sha256, canonical}`, and `signature` + `key_id` go to `rpc_publish_policy_v1`.

The server cannot verify Ed25519, so it enforces only what it can: the key id must be registered and `active`. The device verifies the signature against the pinned public key — that is the real enforcement point, and the reason the function is never in the device's trust path.

The canonical bytes come from Postgres (`rpc_policy_canonical_v1`), not from the function, so what gets signed is byte-identical to what gets hashed. Verified end to end locally: `sha256sum` agreed with `extensions.digest()`, `openssl pkeyutl -verify` accepted the signature, and one appended space made it fail.

Rotation: register the new key as active, publish with it, then retire the old row. `guard_signing_key_transition` keeps key material immutable and makes retirement one-way.

## Onboarding

`rpc_create_family_v1` → `rpc_create_pairing_code_v1` (parent) / `rpc_create_invite_v1` (co-parent), then `rpc_enroll_device_v1` or `rpc_accept_invite_v1` on the joining side. Invite and pairing tokens are bearer credentials: only their SHA-256 is stored, and the plaintext is returned exactly once.

Pairing codes are 8 characters from a 32-symbol alphabet with no `I`, `O`, `0` or `1`, so they can be read aloud. `rpc_enroll_device_v1` refuses any public key that is not PEM `SubjectPublicKeyInfo` — a placeholder key would silently break policy verification later.

## Push (UnifiedPush)

FCM is not used. Under this project's own distribution decision there is no Google Play, so a de-Googled device has no Play Services and no push. UnifiedPush inverts the dependency: the device registers with whichever **distributor** its user installed (ntfy, NextPush, …), and the server POSTs to the endpoint that distributor issues.

- `rpc_register_push_v1` / `rpc_unregister_push_v1` — the device reports where it can be reached. The endpoint may carry a distributor bearer token and WebPush keys; if it carries a token, RLS still limits the row to the owning device, so not even the parent can read it.
- `notify-push` Edge Function — service-role only. It calls `job_push_due_v1` (endpoints whose device has a collectable command) and `job_push_outcome_v1` (record the result), so the function needs no table privileges at all.
- Payload is content-free: `{"v":1,"t":"sync"}`. The distributor sees traffic metadata and nothing else; the device fetches commands and policy from Postgres and verifies the policy signature itself.
- Five consecutive failures disable an endpoint. That is SQL, in `job_push_outcome_v1`, covered by pgTAP.

Encryption follows RFC 8291 (`aes128gcm`) when the distributor issued WebPush keys, and is verified against the RFC's published Appendix A intermediate values — CEK, nonce, 86-octet header, and ciphertext all match. Run both function tests with `tools/test-functions.sh`; no Deno needed, since the shared modules are plain ESM that Node executes directly.

Push remains an accelerator, never load-bearing: every command stays fetchable through `rpc_sync_v1`, so a missing distributor degrades latency only.

## Known gaps

- The parent portal and the Android client are not started. This directory is the backend only.
