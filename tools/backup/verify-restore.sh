#!/usr/bin/env bash
# Restore drill: prove the newest encrypted backup actually restores.
#
# An unverified backup is a belief, not an asset. This script decrypts the
# newest artifact, restores it into a throwaway container, and compares row
# counts for the critical tables against the live source. Nothing is written
# to the production database, and the container is removed on every path.
set -euo pipefail
umask 077

BACKUP_ENV="${BACKUP_ENV:-/etc/phone-diary/backup.env}"
if [[ ! -r "$BACKUP_ENV" ]]; then
  echo "restore: cannot read config $BACKUP_ENV" >&2
  exit 1
fi
set -a
# shellcheck disable=SC1090
. "$BACKUP_ENV"
set +a

: "${BACKUP_DIR:?BACKUP_DIR must be set in $BACKUP_ENV}"
: "${BACKUP_IDENTITY_FILE:?BACKUP_IDENTITY_FILE must be set in $BACKUP_ENV}"
: "${PGDATABASE:=postgres}"
: "${PGUSER:=postgres}"
: "${RESTORE_IMAGE:=public.ecr.aws/supabase/postgres:17.12.0.000}"
export PGDATABASE PGUSER

command -v age >/dev/null || { echo "restore: age is not installed" >&2; exit 1; }
command -v docker >/dev/null || { echo "restore: docker not found" >&2; exit 1; }
[[ -r "$BACKUP_IDENTITY_FILE" ]] || { echo "restore: identity file is unreadable" >&2; exit 1; }

artifact="$(find "$BACKUP_DIR" -maxdepth 1 -type f -name '*.dump.age' -printf '%T@ %p\n' 2>/dev/null | sort -rn | head -1 | cut -d' ' -f2-)"
[[ -n "$artifact" ]] || { echo "restore: no encrypted artifact in $BACKUP_DIR" >&2; exit 1; }
echo "restore: testing $artifact"

# Counts come from the live source, never hardcoded: fixture values from a dev
# database say nothing about a production restore.
count_sql="select (select count(*) from public.families) || ',' ||
                  (select count(*) from public.devices) || ',' ||
                  (select count(*) from public.audit_log);"
if [[ -n "${DB_CONTAINER:-}" ]]; then
  source_counts="$(docker exec -e PGUSER -e PGPASSWORD -e PGDATABASE \
    "$DB_CONTAINER" psql -X -q -tA -d "$PGDATABASE" -c "$count_sql")"
else
  command -v psql >/dev/null || { echo "restore: psql not found" >&2; exit 1; }
  source_counts="$(psql -X -q -tA -d "$PGDATABASE" -c "$count_sql")"
fi
[[ -n "$source_counts" ]] || { echo "restore: could not read source counts" >&2; exit 1; }

plain="$(mktemp "${TMPDIR:-/tmp}/pd-restore-plain.XXXXXX")"
name="pd-restore-drill-$$"
cleanup() {
  docker rm -f "$name" >/dev/null 2>&1 || true
  rm -f -- "$plain"
}
trap cleanup EXIT

age --decrypt --identity "$BACKUP_IDENTITY_FILE" --output "$plain" "$artifact"
[[ -s "$plain" ]] || { echo "restore: decryption produced an empty dump" >&2; exit 1; }

docker run --detach --rm --name "$name" \
  --env POSTGRES_PASSWORD=*** \
  --env POSTGRES_DB="$PGDATABASE" \
  "$RESTORE_IMAGE" >/dev/null

for _ in $(seq 1 60); do
  if docker exec "$name" pg_isready -U postgres -d "$PGDATABASE" >/dev/null 2>&1; then break; fi
  sleep 1
done
docker exec "$name" pg_isready -U postgres -d "$PGDATABASE" >/dev/null 2>&1 \
  || { echo "restore: throwaway database never became ready" >&2; exit 1; }

# pg_isready turns true before the Supabase image finishes bootstrapping its
# auth/storage/graphql schemas and event triggers. Restoring at that instant
# races bootstrap and fails with ownership and missing-OID errors. Wait for the
# bootstrap marker, then let the remaining DDL settle.
for _ in $(seq 1 60); do
  ready="$(docker exec "$name" psql -X -q -tA -U "${RESTORE_DB_USER:-supabase_admin}" \
    -d "$PGDATABASE" -c "select to_regclass('supabase_migrations.schema_migrations') is not null" 2>/dev/null || true)"
  [[ "$ready" == "t" ]] && break
  sleep 1
done
sleep 15

# The Supabase image bootstraps its own auth/storage/graphql schemas and makes
# `postgres` a non-superuser. `supabase_admin` is its superuser; without it the
# restore hits "permission denied" on nearly every Supabase-owned object.
# --clean/--if-exists lets the dump replace the throwaway container's bootstrap
# objects. This is a disposable container, so destroying its contents is safe.
docker exec -i "$name" pg_restore --username "${RESTORE_DB_USER:-supabase_admin}" \
  --clean --if-exists --no-owner --no-privileges \
  --dbname "$PGDATABASE" < "$plain"

restored_counts="$(docker exec "$name" psql -X -q -tA -U postgres -d "$PGDATABASE" -c "$count_sql")"
if [[ "$restored_counts" != "$source_counts" ]]; then
  echo "restore: count mismatch — source=$source_counts restored=$restored_counts" >&2
  exit 1
fi

echo "restore: PASS — families/devices/audit_log counts match ($restored_counts)"
