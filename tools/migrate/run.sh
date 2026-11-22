#!/usr/bin/env bash
# Apply migrations and run the SQL test suite against a throwaway PostgreSQL.
#
#   ./tools/migrate/run.sh
#   IMG=postgres:17 ./tools/migrate/run.sh
#
# Uses Docker because the migrations must be proven on a real Postgres before
# they are pushed to the hosted project. Nothing here touches a hosted database.
set -euo pipefail

IMG="${IMG:-postgres:17}"
NAME="${NAME:-pd-migrate}"
PORT="${PORT:-55434}"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

cleanup() { docker rm -f "$NAME" >/dev/null 2>&1 || true; }
trap cleanup EXIT

docker rm -f "$NAME" >/dev/null 2>&1 || true
docker run -d --rm --name "$NAME" -e POSTGRES_HOST_AUTH_METHOD=trust \
  -p "${PORT}:5432" "$IMG" >/dev/null

printf 'waiting for postgres'
for _ in $(seq 1 60); do
  if docker exec "$NAME" psql -U postgres -tAc 'select 1' >/dev/null 2>&1; then
    echo ' ready'; break
  fi
  printf '.'; sleep 1
done

for f in "$ROOT"/supabase/migrations/*.sql; do
  echo "apply  $(basename "$f")"
  docker exec -i "$NAME" psql -U postgres -q -v ON_ERROR_STOP=1 -f - < "$f"
done

for f in "$ROOT"/supabase/tests/*.sql; do
  echo "test   $(basename "$f")"
  docker exec -i "$NAME" psql -U postgres -q -v ON_ERROR_STOP=1 -f - < "$f"
done

echo
echo "MIGRATIONS AND TESTS: ALL GREEN"
