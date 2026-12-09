#!/usr/bin/env bash
# Apply migrations and run the SQL test suite against a throwaway PostgreSQL.
#
#   ./tools/migrate/run.sh
#   IMG=pgvector/pgvector:pg17 ./tools/migrate/run.sh   # migrations only; that image has no pgTAP
#   KEEP=1 ./tools/migrate/run.sh                       # leave the container for inspection
#
# Uses Docker because the migrations must be proven on a real Postgres before
# they are pushed to the hosted project. Nothing here touches a hosted database,
# and the container is thrown away on every path.
#
# The image is built from tools/migrate/Dockerfile: PostgreSQL 17 with pgvector
# and pgTAP, and nothing Supabase-specific. That is deliberate — this script is
# also the proof that the schema is portable, so it must not be the platform
# image doing the platform's favours. (The Supabase image also preloads pg_cron,
# and asking for `create extension pg_cron` there terminates the connection
# instead of hitting the guarded block's exception.)
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"

IMG="${IMG:-pd-migrate:17}"
NAME="${NAME:-pd-migrate}"
PORT="${PORT:-55434}"

if ! command -v docker >/dev/null 2>&1; then
  echo "run: docker is required (the chain is proven on a real server, not on paper)" >&2
  exit 1
fi

# The default image is ours, so build it on first use instead of failing with a
# pull error that does not say what is missing.
if ! docker image inspect "$IMG" >/dev/null 2>&1; then
  echo "build  $IMG"
  docker build --quiet --tag "$IMG" "$HERE" >/dev/null
fi

cleanup() {
  if [[ "${KEEP:-0}" == "1" ]]; then
    echo "kept   $NAME (port $PORT) — docker rm -f $NAME when done"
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
for _ in $(seq 1 90); do
  # Two successes in a row: initdb runs a temporary server on the same socket
  # before the real one starts, so one lucky connection is not readiness.
  if docker exec "$NAME" psql -U postgres -tAc 'select 1' >/dev/null 2>&1; then
    sleep 1
    if docker exec "$NAME" psql -U postgres -tAc 'select 1' >/dev/null 2>&1; then
      ready=1
      echo ' ready'
      break
    fi
  fi
  printf '.'; sleep 1
done
[[ "$ready" == "1" ]] || { echo; echo "run: postgres in $IMG never became ready" >&2; exit 1; }

for f in "$ROOT"/supabase/migrations/*.sql; do
  echo "apply  $(basename "$f")"
  docker exec -i "$NAME" psql -U postgres -q -v ON_ERROR_STOP=1 -f - < "$f"
done

# Two platform defaults a bare server has to be told about, because the tests
# exercise roles the way the API does:
#
#  * the API roles can use `extensions`, where pgTAP and pgcrypto live (a
#    hosted project grants this by default; here it is stated):
#  * `extensions` is on the connection's search_path, because pgTAP calls its
#    own functions unqualified.
#
# Both are configuration the deployment owns. The migrations themselves run
# without either, so they cannot come to depend on them.
docker exec -i "$NAME" psql -U postgres -q -v ON_ERROR_STOP=1 -c "
  grant usage on schema extensions to anon, authenticated, service_role;
  grant execute on all functions in schema extensions to anon, authenticated, service_role;
  grant select on all tables in schema extensions to anon, authenticated, service_role;"

for f in "$ROOT"/supabase/tests/*.sql; do
  echo "test   $(basename "$f")"
  # psql exits 0 even when a pgTAP assertion fails: the failure is a line of
  # output, not an error. Reading the TAP stream is the only way this script can
  # say "green" and mean it.
  tap="$(mktemp "${TMPDIR:-/tmp}/pd-tap.XXXXXX")"
  if ! docker exec -i -e PGOPTIONS="-c search_path=public,extensions" "$NAME" \
      psql -U postgres -q -v ON_ERROR_STOP=1 -f - < "$f" | tee "$tap"; then
    rm -f -- "$tap"
    echo "run: $(basename "$f") did not execute" >&2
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
