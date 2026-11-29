#!/usr/bin/env bash
# Nightly encrypted backup of the Phone Diary Postgres database.
#
# The database is dumped in custom format (so pg_restore can restore objects
# selectively) and encrypted with age before it touches disk. Plaintext dumps
# never exist in the backup directory; a failed run leaves no partial artifact.
#
# Connection settings, the age recipient and the backup directory come from
# BACKUP_ENV (default /etc/phone-diary/backup.env) — never from Git, never from
# command-line arguments.
set -euo pipefail
umask 077

BACKUP_ENV="${BACKUP_ENV:-/etc/phone-diary/backup.env}"
if [[ ! -r "$BACKUP_ENV" ]]; then
  echo "backup: cannot read config $BACKUP_ENV" >&2
  exit 1
fi
set -a
# shellcheck disable=SC1090
. "$BACKUP_ENV"
set +a

: "${BACKUP_DIR:?BACKUP_DIR must be set in $BACKUP_ENV}"
: "${BACKUP_AGE_PUBLIC_KEY:?BACKUP_AGE_PUBLIC_KEY must be set in $BACKUP_ENV}"
: "${PGDATABASE:=postgres}"
: "${PGUSER:=postgres}"
export PGDATABASE PGUSER

command -v age >/dev/null || { echo "backup: age is not installed" >&2; exit 1; }
mkdir -p -- "$BACKUP_DIR"

# Prefer running pg_dump inside the pinned database container: the host may not
# have PostgreSQL client binaries, while the container always matches the
# server version. Host binaries remain supported for non-Docker deployments.
if [[ -n "${DB_CONTAINER:-}" ]]; then
  command -v docker >/dev/null || { echo "backup: docker not found" >&2; exit 1; }
  dump() {
    docker exec \
      -e PGUSER -e PGPASSWORD -e PGDATABASE \
      "$DB_CONTAINER" pg_dump --format=custom --no-password --dbname="$PGDATABASE"
  }
else
  command -v pg_dump >/dev/null || { echo "backup: pg_dump not found" >&2; exit 1; }
  dump() { pg_dump --format=custom --no-password --dbname="$PGDATABASE"; }
fi

stamp="$(date -u +%Y%m%dT%H%M%SZ)"
tmp="$BACKUP_DIR/.pending-$stamp-$$.dump.age"
final="$BACKUP_DIR/pd-$stamp.dump.age"

trap 'rm -f -- "$tmp"' EXIT

# pipefail means a dump failure cannot be mistaken for a successful encryption.
dump | age --recipient "$BACKUP_AGE_PUBLIC_KEY" --output "$tmp"
chmod 600 -- "$tmp"
[[ -s "$tmp" ]] || { echo "backup: empty artifact, refusing to publish" >&2; exit 1; }

mv -- "$tmp" "$final"
trap - EXIT

# Prune only after a successful, non-empty new artifact exists. Failures above
# leave older backups alone so a broken run never destroys recovery options.
find "$BACKUP_DIR" -maxdepth 1 -type f -name '*.dump.age' -mtime +30 -delete

echo "backup: wrote $final"
