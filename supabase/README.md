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

| Version | Name |
|---|---|
| 20261122001346 | `0001_extensions_and_roles` |
| 20261122001357 | `0002_identity` |
| 20261122001405 | `0003_devices` |
| 20261122002051 | `0004_default_privileges` |

Source of truth is `supabase/migrations/` in this repository. The hosted history was applied through the Supabase MCP tool; if the CLI is adopted later, run `supabase db pull` once and reconcile the diff so the two agree.

## Verification performed on the hosted database

| Check | Result |
|---|---|
| Client write grants (`INSERT/UPDATE/DELETE/TRUNCATE/REFERENCES/TRIGGER` for `anon`, `authenticated`) | **0** |
| Tables without RLS | **0** of 8 |
| Non-SELECT policies | **0** |
| Table privileges held by `anon` | **0** |
| Cross-family read isolation (user A sees family A, not B) | 1 family, 1 device visible; 0 leaks |
| Write attempt as `authenticated` | rejected `42501: permission denied for table devices` |
| Newly created table grants to API roles | `NONE` after 0004 |

## Platform finding worth remembering

Supabase's default ACL for role `postgres` granted `anon` and `authenticated` the full `arwdDxtm` privilege set on every table, sequence, and function created by that role:

```text
{postgres=arwdDxtm/postgres,anon=arwdDxtm/postgres,authenticated=arwdDxtm/postgres,service_role=arwdDxtm/postgres}
```

Every new table was therefore world-writable until an explicit `REVOKE`. Migrations 0002–0003 revoke per object, which is why the suite passed; `0004` closes the default so future tables start closed. Defaults for `supabase_admin` (objects created from the dashboard) cannot be altered this way, so per-object revokes and the test suite remain the control.

## Local verification

```bash
./tools/migrate/run.sh                                  # uses postgres:17
IMG=firecrawl-nuq-postgres:latest ./tools/migrate/run.sh  # offline-friendly image
```

Applies every migration to a throwaway container, then runs `supabase/tests/*.sql`. Current state: all green.

## Known gaps

- `supabase/config.toml` is not present; the CLI is not installed on this host, so the local stack is driven by `tools/migrate/run.sh` rather than `supabase start`.
- No Edge Function deployed yet. `sign-policy` is the only required one (§19.2).
- Migrations 0005+ (policy, commands, ingest) are not written.
