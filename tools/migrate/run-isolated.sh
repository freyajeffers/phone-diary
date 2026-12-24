#!/usr/bin/env bash
# Isolated SQL gate: a throwaway PostgreSQL (the pinned pgvector+pgtap image),
# this worktree's migrations in order, then this worktree's pgTAP suite.
#
#   tools/migrate/run.sh                     # whole suite
#   KEEP=1 tools/migrate/run.sh              # keep the container to poke at
#   ONLY=88_b1_sql_round9.sql tools/migrate/run.sh   # one file (still migrates all)
#
# Why a private copy instead of a parameter on the shared script: the shared
# tools/migrate/run.sh is edited by the P1 stream for the same Round-9 work, so a
# parameter here would be their file's merge conflict. This wrapper hardcodes
# ONLY-in-this-copy and delegates everything else, so the two streams never
# write the same line.
#
# What differs from a plain run:
#   * ONLY=<file> runs just that pgTAP file (debugging one assertion);
#   * the API roles get the same grants Supabase gives them *except*
#     `select on auth.users`, which is the grant R9-PG-06 removes: the shared
#     script re-grants it after the migrations, which cancels the migration's own
#     revoke and makes that assertion unprovable.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
NAME="${NAME:-pd-migrate-p2}"
PORT="${PORT:-55436}"
IMG="${IMG:-pd-migrate:17-pgtap}"
ONLY="${ONLY:-}"

cleanup() {
  if [ "${KEEP:-0}" = "1" ]; then
    echo "kept   $NAME (port $PORT) -- docker rm -f $NAME when done"
    return
  fi
  docker rm -f "$NAME" >/dev/null 2>&1 || true
}
trap cleanup EXIT

docker rm -f "$NAME" >/dev/null 2>&1 || true
docker run -d --rm --name "$NAME" -e POSTGRES_HOST_AUTH_METHOD=trust \
  -p "${PORT}:5432" "$IMG" >/dev/null

printf 'waiting for postgres'
ready=0
for _ in $(seq 1 60); do
  if docker exec "$NAME" pg_isready -U postgres -d postgres >/dev/null 2>&1 &&
     docker exec "$NAME" psql -U postgres -d postgres -tAc 'select 1' >/dev/null 2>&1; then
    ready=$((ready + 1))
    if [ "$ready" -ge 2 ]; then echo ' ready'; break; fi
  else
    ready=0
  fi
  printf '.'; sleep 1
done
if [ "$ready" -lt 2 ]; then echo ' postgres did not become ready' >&2; exit 1; fi

# The Supabase seams the clean-room image lacks (pg_cron, Vault, GoTrue).
docker exec -i -e PGOPTIONS='-c search_path=public,extensions' "$NAME" \
  psql -U postgres -q -v ON_ERROR_STOP=1 <<'SQL'
create schema if not exists cron;
create table if not exists cron.job (
  jobid bigserial primary key, schedule text not null, command text not null,
  jobname text not null unique);
create or replace function cron.schedule(p_jobname text, p_schedule text, p_command text)
returns bigint language sql as $$
  insert into cron.job (jobname, schedule, command)
  values (p_jobname, p_schedule, p_command)
  on conflict (jobname) do update set schedule = excluded.schedule, command = excluded.command
  returning jobid $$;
create or replace function cron.unschedule(p_jobid bigint)
returns boolean language plpgsql as $$
begin delete from cron.job where jobid = p_jobid; return found; end $$;
create schema if not exists vault;
create table if not exists vault.decrypted_secrets (name text primary key, decrypted_secret text);
create schema if not exists auth;
create table if not exists auth.users (
  id uuid primary key, email text, email_confirmed_at timestamptz,
  is_anonymous boolean not null default false,
  created_at timestamptz not null default now());
create or replace function auth.uid() returns uuid language sql stable as $$
  select nullif(current_setting('request.jwt.claims', true)::jsonb ->> 'sub', '')::uuid $$;
create or replace function auth.jwt() returns jsonb language sql stable as $$
  select coalesce(current_setting('request.jwt.claims', true)::jsonb, '{}'::jsonb) $$;
create or replace function auth.role() returns text language sql stable as $$
  select coalesce(current_setting('request.jwt.claims', true)::jsonb ->> 'role', current_user) $$;
SQL

for f in "$ROOT"/supabase/migrations/*.sql; do
  echo "apply  $(basename "$f")"
  docker exec -e PGOPTIONS='-c search_path=public,extensions' -i "$NAME" \
    psql -U postgres -q -v ON_ERROR_STOP=1 -f - < "$f"
done

# Supabase's own grants to the API roles, minus `select on auth.users` (R9-PG-06).
docker exec -e PGOPTIONS='-c search_path=public,extensions' "$NAME" \
  psql -U postgres -q -v ON_ERROR_STOP=1 -c \
  'grant usage on schema extensions to postgres, anon, authenticated, service_role; grant execute on all functions in schema extensions to postgres, anon, authenticated, service_role; grant usage on schema auth to postgres, anon, authenticated, service_role; grant select on auth.users to postgres, service_role;'

files=("$ROOT"/supabase/tests/*.sql)
if [ -n "$ONLY" ]; then files=("$ROOT"/supabase/tests/"$ONLY"); fi

for f in "${files[@]}"; do
  echo "test   $(basename "$f")"
  docker exec "$NAME" mkdir -p /work/tests/lib
  docker cp "$ROOT/supabase/tests/lib/." "$NAME:/work/tests/lib/" 2>/dev/null || true
  tap="$(mktemp "${TMPDIR:-/tmp}/pd-tap.XXXXXX")"
  set +e
  docker exec -w /work/tests -e PGOPTIONS='-c search_path=public,extensions' -i "$NAME" \
    psql -U postgres -q -v ON_ERROR_STOP=1 -f - < "$f" > "$tap" 2>&1
  psql_status=$?
  set -e
  cat "$tap"
  if (( psql_status != 0 )); then
    rm -f -- "$tap"
    echo "run: $(basename "$f") did not execute (psql=$psql_status)" >&2
    exit 1
  fi
  if grep -qE '^[[:space:]]*not ok|Looks like you failed' "$tap"; then
    rm -f -- "$tap"
    echo "run: $(basename "$f") reported a failing assertion" >&2
    exit 1
  fi
  rm -f -- "$tap"
done

echo
echo "MIGRATIONS AND TESTS: ALL GREEN (isolated ${NAME})"
