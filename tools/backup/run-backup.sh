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
#
# Every run, successful or not, writes a completion sentinel
# (/var/lib/phone-diary/backup-status.json, 0640) with the UTC start and finish, the
# exit code, the published size and SHA-256. That file is the only thing the portal
# and the SLO watchdog read: an operator should not have to parse journald to learn
# that the backup has been failing since Tuesday. It holds no key, no recipient and
# no connection string — a status file is not a secret store.
set -euo pipefail
umask 077

BACKUP_ENV="${BACKUP_ENV:-/etc/phone-diary/backup.env}"
STATUS_FILE="${BACKUP_STATUS_FILE:-/var/lib/phone-diary/backup-status.json}"
STARTED_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
STATUS="failed"
EXIT_CODE=1
BYTES=0
DIGEST=""
PUBLISHED=""
tmp=""

# Atomic replace: a reader either sees the previous status or the new one, never a
# half-written document. Failure to write is reported but does not change the exit
# status — the backup's own result is what the unit reports.
write_status() {
  local target_tmp="${STATUS_FILE}.tmp.$$"
  local finished_at
  finished_at="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  mkdir -p -- "$(dirname -- "$STATUS_FILE")" 2>/dev/null || true
  {
    printf '{\n'
    printf '  "status": "%s",\n' "$STATUS"
    printf '  "started_at": "%s",\n' "$STARTED_AT"
    printf '  "finished_at": "%s",\n' "$finished_at"
    printf '  "exit_code": %s,\n' "$EXIT_CODE"
    printf '  "bytes": %s,\n' "$BYTES"
    printf '  "sha256": "%s",\n' "$DIGEST"
    printf '  "artifact": "%s"\n' "${PUBLISHED##*/}"
    printf '}\n'
  } >"$target_tmp" 2>/dev/null || {
    rm -f -- "$target_tmp"
    echo "backup: could not write status file $STATUS_FILE" >&2
    return 0
  }
  chmod 640 -- "$target_tmp" 2>/dev/null || true
  mv -f -- "$target_tmp" "$STATUS_FILE" 2>/dev/null || rm -f -- "$target_tmp"
}

on_exit() {
  EXIT_CODE=$?
  if [ "$EXIT_CODE" -eq 0 ]; then STATUS="ok"; fi
  [ -n "$tmp" ] && rm -f -- "$tmp"
  write_status
}
trap on_exit EXIT

if [[ ! -r "$BACKUP_ENV" ]]; then
  echo "backup: cannot read config $BACKUP_ENV" >&2
  exit 1
fi
set -a
# shellcheck disable=SC1090
. "$BACKUP_ENV"
set +a

# Public-key-only backups (`W12-02G`, ADV-7): the `age` recipient is public and may live on
# the server; the matching identity (`AGE-SECRET-KEY-…`) is held offline by the parent.
# A server that holds it can decrypt every historical backup itself — so a backup.env
# carrying one is refused before any dump runs, and the refusal is recorded in the status
# file like any other failed run. Both the file (an identity pasted into a variable) and the
# environment (the variable exported by the unit) are checked: either is the same mistake.
if grep -q 'AGE-SECRET-KEY-' "$BACKUP_ENV" 2>/dev/null; then
  echo "backup: refusing to run: $BACKUP_ENV contains an age private key (AGE-SECRET-KEY-). Only the public recipient (age1…) may live on this host." >&2
  exit 1
fi
if env | grep -q '^[A-Za-z_][A-Za-z0-9_]*=.*AGE-SECRET-KEY-'; then
  echo "backup: refusing to run: an environment variable carries an age private key (AGE-SECRET-KEY-). Keep the identity offline with the parent." >&2
  exit 1
fi
if [ -n "${BACKUP_AGE_SECRET_KEY:-}" ] || [ -n "${AGE_SECRET_KEY:-}" ]; then
  echo "backup: refusing to run: a secret-key variable is present. Only BACKUP_AGE_PUBLIC_KEY may be configured here." >&2
  exit 1
fi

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

# pipefail means a dump failure cannot be mistaken for a successful encryption.
dump | age --recipient "$BACKUP_AGE_PUBLIC_KEY" --output "$tmp"
chmod 600 -- "$tmp"
[[ -s "$tmp" ]] || { echo "backup: empty artifact, refusing to publish" >&2; exit 1; }

mv -- "$tmp" "$final"
tmp=""
PUBLISHED="$final"
BYTES="$(stat -c %s -- "$final")"
DIGEST="$(sha256sum -- "$final" | awk '{print $1}')"

# Prune only after a successful, non-empty new artifact exists. Failures above
# leave older backups alone so a broken run never destroys recovery options.
find "$BACKUP_DIR" -maxdepth 1 -type f -name '*.dump.age' -mtime +30 -delete

echo "backup: wrote $final"
