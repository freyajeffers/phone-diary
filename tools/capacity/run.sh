#!/usr/bin/env bash
# Re-measure the storage ceiling in §19.4 against the schema that actually ships.
#
# Why a script: the previous numbers came from a hand-built container whose schema
# drifted. `daily_summaries`, for one, was loaded into a measurement years before any
# migration created it, so the published ceiling counted a table the product did not have
# (the v7 rollups now create and load it). A measurement you cannot re-run is a number you
# cannot defend.
#
# Usage:  tools/capacity/run.sh [devices] [container]
# Needs:  the local Supabase stack running (for the schema dump).
set -euo pipefail

DEVICES=${1:-100}
CONTAINER=${2:-pdmeasure}
# Not plain postgres: `vector` is a third-party extension, and the schema dump cannot
# apply without it. The pgvector image is the same PostgreSQL with the extension built in.
IMAGE=${IMAGE:-pgvector/pgvector:pg17}
HERE=$(cd "$(dirname "$0")" && pwd)
SRC=supabase_db_phone-diary

cleanup() {
  docker rm -f "$CONTAINER" >/dev/null 2>&1 || true
}
# On failure the container is kept: a syntax error in one statement should not cost a
# ten-minute reload of 200k events, 360k buckets and 200k vectors.
failed=0
trap '[ "$failed" = "0" ] && cleanup' EXIT
trap 'failed=1' ERR

echo "== schema dump from $SRC"
docker exec "$SRC" pg_dump -U postgres -d postgres --schema-only --schema=public \
  --no-owner --no-privileges > /tmp/pd-schema-raw.sql

# Three edits the dump needs before it will apply to a bare Postgres:
#  - the extensions live in a schema the dump does not create;
#  - `create schema public` conflicts with the one that already exists;
#  - functions are emitted before the tables they read, so bodies must not be checked.
# Foreign keys are dropped deliberately: `created_by` is NOT NULL and the load inserts
# against a synthetic family graph, so keeping them fails the first insert. They cost
# metadata, not row storage (README §Caveats).
# Extension placement comes from the live database, not from a guess: this stack keeps
# `vector` and `pg_trgm` in public and `pgcrypto` in extensions, so a column typed
# `public.vector` cannot be created by an extension installed elsewhere.
{
  # Inside the redirect: written to the terminal, these lines look right in the log and
  # leave the dumped schema with no extensions at all — which then fails on the first
  # `public.vector` column.
  echo "create schema if not exists extensions;"
  docker exec "$SRC" psql -U postgres -tAc "
    select 'create extension if not exists ' || quote_ident(e.extname)
           || ' with schema ' || quote_ident(n.nspname) || ';'
    from pg_extension e join pg_namespace n on n.oid = e.extnamespace
    where e.extname in ('vector','pg_trgm','pgcrypto','uuid-ossp')
    order by 1;"
  echo "set check_function_bodies = false;"
  echo "set search_path = public, extensions;"
  # Statement-aware filtering, because pg_dump wraps:
  #  - policies over several lines, so deleting the first line leaves `FROM public.…`
  #    at column 0 and the load dies on a syntax error at FROM;
  #  - foreign keys as an `ALTER TABLE ONLY` line plus an `ADD CONSTRAINT` line, so the
  #    pair must go together or the ALTER is left with no action.
  # Policies name auth.uid(), which does not exist outside Supabase, and they are
  # metadata rather than storage — the README already excludes them from the model.
  # `COMMENT ON POLICY` goes with them: once the policy is stripped, the comment names
  # an object that no longer exists (20261209220000 adds one for alerts_read), so the
  # load would die on it just the same.
  LC_ALL=C awk '
    function flush() { if (hold != "") { print hold; hold = "" } }
    {
      line = $0; low = tolower(line)
      if (inskip) { if (line ~ /;[[:space:]]*$/) inskip = 0; next }
      if (low ~ /^(create|comment on) policy( |$)/) {
        if (line !~ /;[[:space:]]*$/) inskip = 1
        next
      }
      if (low ~ /^(create|alter) schema public/) next
      if (low ~ /^alter table .* (enable|disable) row level security/) next
      if (line ~ /^ALTER TABLE ONLY /) { flush(); hold = line; next }
      if (hold != "") {
        if (line ~ /ADD CONSTRAINT .* FOREIGN KEY/) { hold = ""; next }
        flush()
      }
      print
    }
    END { flush() }
  ' /tmp/pd-schema-raw.sql
} > "$HERE/schema.sql"

echo "== container"
cleanup
docker run -d --rm --name "$CONTAINER" -e POSTGRES_HOST_AUTH_METHOD=trust "$IMAGE" >/dev/null
until docker exec "$CONTAINER" psql -U postgres -tAc 'select 1' >/dev/null 2>&1; do sleep 1; done

echo "== schema"
docker cp "$HERE/schema.sql"           "$CONTAINER":/tmp/schema.sql
docker cp "$HERE/load.sql"             "$CONTAINER":/tmp/load.sql
docker cp "$HERE/load-additions.sql"   "$CONTAINER":/tmp/load-additions.sql
docker cp "$HERE/measure.sql"          "$CONTAINER":/tmp/measure.sql
docker exec "$CONTAINER" psql -U postgres -q -v ON_ERROR_STOP=1 -f /tmp/schema.sql

echo "== load: $DEVICES devices"
docker exec "$CONTAINER" psql -U postgres -q -v ON_ERROR_STOP=1 -v "devices=$DEVICES" -f /tmp/load.sql
docker exec "$CONTAINER" psql -U postgres -q -v ON_ERROR_STOP=1 -f /tmp/load-additions.sql

echo "== measure"
docker exec "$CONTAINER" psql -U postgres -v "devices=$DEVICES" -f /tmp/measure.sql
