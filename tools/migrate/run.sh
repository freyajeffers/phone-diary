#!/usr/bin/env bash
# Apply migrations and run the SQL test suite against a throwaway PostgreSQL.
#
#   ./tools/migrate/run.sh
#   IMG=pgvector/pgvector:pg17 ./tools/migrate/run.sh
#
# Uses Docker because the migrations must be proven on a real Postgres before
# they are pushed to the hosted project. Nothing here touches a hosted database.
set -euo pipefail

if ! command -v docker >/dev/null 2>&1; then
  echo "run: docker is required (the chain is proven on a real server, not on paper)" >&2
  exit 1
fi

# The migrations use the vector extension; plain postgres:17 cannot apply them.
DEFAULT_IMG="pd-migrate:17-pgtap"
IMG="${IMG:-$DEFAULT_IMG}"
NAME="${NAME:-pd-migrate}"
PORT="${PORT:-55434}"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

if [ "$IMG" = "$DEFAULT_IMG" ]; then
  docker build --quiet -t "$IMG" "$ROOT/tools/migrate" >/dev/null
fi

cleanup() {
  if [ "${KEEP:-0}" = "1" ]; then
    echo "kept   $NAME (port $PORT) — docker rm -f $NAME when done"
    return
  fi
  docker rm -f "$NAME" >/dev/null 2>&1 || true
}
trap cleanup EXIT

docker rm -f "$NAME" >/dev/null 2>&1 || true
docker run -d --rm --name "$NAME" -e POSTGRES_HOST_AUTH_METHOD=trust \
  -p "127.0.0.1:${PORT}:5432" "$IMG" >/dev/null

printf 'waiting for postgres'
ready=0
for _ in $(seq 1 60); do
  if docker exec "$NAME" pg_isready -U postgres -d postgres >/dev/null 2>&1 \
      && docker exec "$NAME" psql -U postgres -d postgres -tAc 'select 1' >/dev/null 2>&1; then
    ready=$((ready + 1))
    if [ "$ready" -ge 2 ]; then
      echo ' ready'; break
    fi
  else
    ready=0
  fi
  printf '.'; sleep 1
done
if [ "$ready" -lt 2 ]; then
  echo ' postgres did not become ready' >&2
  exit 1
fi

# Supabase owns pg_cron and Vault, while the clean-room image intentionally does
# not. Provide narrow compatibility shims so migrations and pgTAP can verify the
# application contracts without pretending that jobs actually execute or that a
# production secret exists.
docker exec -i -e PGOPTIONS='-c search_path=public,extensions' "$NAME" \
  psql -U postgres -q -v ON_ERROR_STOP=1 <<'SQL'
create schema if not exists cron;
create table if not exists cron.job (
  jobid bigserial primary key,
  schedule text not null,
  command text not null,
  jobname text not null unique
);
create or replace function cron.schedule(p_jobname text, p_schedule text, p_command text)
returns bigint language sql as $$
  insert into cron.job (jobname, schedule, command)
  values (p_jobname, p_schedule, p_command)
  on conflict (jobname) do update
    set schedule = excluded.schedule, command = excluded.command
  returning jobid
$$;
create or replace function cron.unschedule(p_jobid bigint)
returns boolean language plpgsql as $$
begin
  delete from cron.job where jobid = p_jobid;
  return found;
end
$$;
create schema if not exists vault;
create table if not exists vault.decrypted_secrets (
  name text primary key,
  decrypted_secret text
);
create schema if not exists auth;
create table if not exists auth.users (
  id uuid primary key,
  email text,
  email_confirmed_at timestamptz,
  is_anonymous boolean not null default false,
  created_at timestamptz not null default now()
);
create or replace function auth.uid()
returns uuid language sql stable as $$
  select nullif(current_setting('request.jwt.claims', true)::jsonb ->> 'sub', '')::uuid
$$;
create or replace function auth.jwt()
returns jsonb language sql stable as $$
  select coalesce(current_setting('request.jwt.claims', true)::jsonb, '{}'::jsonb)
$$;
create or replace function auth.role()
returns text language sql stable as $$
  select coalesce(current_setting('request.jwt.claims', true)::jsonb ->> 'role', current_user)
$$;
SQL

for f in "$ROOT"/supabase/migrations/*.sql; do
  echo "apply  $(basename "$f")"
  docker exec -e PGOPTIONS='-c search_path=public,extensions' -i "$NAME" \
    psql -U postgres -q -v ON_ERROR_STOP=1 -f - < "$f"
done

# Migration hardening closes the extensions schema. The clean-room test runner
# must explicitly receive the same grants that Supabase gives its API roles.
docker exec -e PGOPTIONS='-c search_path=public,extensions' "$NAME" \
  psql -U postgres -q -v ON_ERROR_STOP=1 -c \
  'grant usage on schema extensions to postgres, anon, authenticated, service_role; grant execute on all functions in schema extensions to postgres, anon, authenticated, service_role; grant usage on schema auth to postgres, anon, authenticated, service_role; grant select on auth.users to postgres, anon, authenticated, service_role;'

for f in "$ROOT"/supabase/tests/*.sql; do
  echo "test   $(basename "$f")"
  # The tests source lib/*.psql, so they run from a copy inside the container.
  docker exec "$NAME" mkdir -p /work/tests/lib
  docker cp "$ROOT/supabase/tests/lib/." "$NAME:/work/tests/lib/" 2>/dev/null || true
  # psql exits 0 even when a pgTAP assertion fails: inspect the TAP stream.
  # The pipe's status is psql's, not tee's; checking only the pipeline would let
  # a file that never executed report ALL GREEN. Capture psql's status directly.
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
echo "MIGRATIONS AND TESTS: ALL GREEN — schema portability proven on $IMG"
