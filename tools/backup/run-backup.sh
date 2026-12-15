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
manifest_tmp=""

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
  [ -n "$manifest_tmp" ] && rm -f -- "$manifest_tmp"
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
: "${PGHOST:=127.0.0.1}"
: "${PGPORT:=54322}"
: "${PGUSER:=backup_reader}"

# Least privilege (R3-02). The dump used to run inside the database container as the
# `postgres` superuser, which meant the backup service needed `docker.sock` — root
# equivalent on the host — and handed `PGPASSWORD` to `docker exec -e`. Three rules replace
# that: the client is the host's own pg_dump over loopback, the role is a reader that cannot
# write (`backup_reader`: nologin, BYPASSRLS but no blanket read grant — a dump that honours
# RLS is not a backup — created by migration 20261209204000), and the password lives in a
# 0600 `.pgpass` rather than the environment.
case "$PGHOST" in
  127.0.0.1|localhost|::1) ;;
  *)
    echo "backup: refusing to run: PGHOST is '$PGHOST'. The backup connects to the database over loopback (127.0.0.1) only." >&2
    exit 1
    ;;
esac
if [ -n "${PGPASSWORD:-}" ]; then
  echo "backup: refusing to run: PGPASSWORD is set. Put the password in a 0600 PGPASSFILE instead of the environment." >&2
  exit 1
fi
if [[ "$PGUSER" == "postgres" || "$PGUSER" == "supabase_admin" ]] && [ "${BACKUP_ALLOW_SUPERUSER:-0}" != "1" ]; then
  echo "backup: refusing to run: PGUSER is '$PGUSER'. The backup role is backup_reader (read-only, BYPASSRLS); set BACKUP_ALLOW_SUPERUSER=1 only for a one-off manual recovery." >&2
  exit 1
fi
if [ -z "${PGPASSFILE:-}" ]; then
  if [ -r /etc/phone-diary/pgpass ]; then
    PGPASSFILE=/etc/phone-diary/pgpass
  else
    echo "backup: refusing to run: PGPASSFILE is not set and /etc/phone-diary/pgpass does not exist." >&2
    exit 1
  fi
fi
if [ ! -r "$PGPASSFILE" ]; then
  echo "backup: refusing to run: cannot read PGPASSFILE $PGPASSFILE." >&2
  exit 1
fi
# A group- or world-readable password file is not a password file. Check the mode on the
# resolved file (not a symlink) before pg_dump is allowed to read it.
PGPASS_MODE="$(stat -c '%a' -- "$(readlink -f -- "$PGPASSFILE")")"
if [ "$PGPASS_MODE" != "600" ] && [ "$PGPASS_MODE" != "400" ]; then
  echo "backup: refusing to run: PGPASSFILE has mode $PGPASS_MODE; it must be 0600." >&2
  exit 1
fi
export PGDATABASE PGUSER PGHOST PGPORT PGPASSFILE

command -v age >/dev/null || { echo "backup: age is not installed" >&2; exit 1; }
command -v pg_dump >/dev/null || { echo "backup: pg_dump not found; install the PostgreSQL client binaries" >&2; exit 1; }
mkdir -p -- "$BACKUP_DIR"

dump() {
  pg_dump --format=custom --no-password \
    --host="$PGHOST" --port="$PGPORT" --username="$PGUSER" --dbname="$PGDATABASE"
}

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

# The sidecar is the recorded digest the restore drill trusts first. The old script left it to
# the status file, which is overwritten by the next run.
printf '%s  %s\n' "$DIGEST" "$(basename -- "$final")" >"$final.sha256"
chmod 600 -- "$final.sha256"

# Off-host WORM copy (KB-W12-02E): the encrypted dump, its SHA-256 and a zero-PII manifest
# carrying the aggregate family_chain head digest go to the parent-owned Object Lock bucket
# before local pruning. A failure here fails the run and leaves every local backup alone,
# which is the safe direction: off-host shipping is a gate, not a best effort.
WORM_CONFIGURED=0
if [[ -n "${BACKUP_WORM_ENDPOINT:-}" || -n "${BACKUP_WORM_LOCAL_DIR:-}" ]]; then
  WORM_CONFIGURED=1
fi

if [[ "$WORM_CONFIGURED" == "1" ]]; then
  worm_put="${BACKUP_WORM_PUT_SCRIPT:-/usr/local/lib/phone-diary/worm_put.mjs}"
  [[ -r "$worm_put" ]] || { echo "backup: WORM helper $worm_put is not readable" >&2; exit 1; }
  command -v node >/dev/null || { echo "backup: node is required for off-host WORM shipping" >&2; exit 1; }

  if [[ -n "${BACKUP_WORM_LOCAL_DIR:-}" ]]; then
    export PD_WORM_LOCAL_DIR="$BACKUP_WORM_LOCAL_DIR"
    unset PD_WORM_ENDPOINT PD_WORM_BUCKET PD_WORM_REGION PD_WORM_ACCESS_KEY PD_WORM_SECRET_KEY || true
  else
    export PD_WORM_ENDPOINT="$BACKUP_WORM_ENDPOINT"
    export PD_WORM_BUCKET="${BACKUP_WORM_BUCKET:?BACKUP_WORM_BUCKET must be set for WORM shipping}"
    export PD_WORM_REGION="${BACKUP_WORM_REGION:-auto}"
    export PD_WORM_ACCESS_KEY="${BACKUP_WORM_ACCESS_KEY:?BACKUP_WORM_ACCESS_KEY must be set for WORM shipping}"
    export PD_WORM_SECRET_KEY="${BACKUP_WORM_SECRET_KEY:?BACKUP_WORM_SECRET_KEY must be set for WORM shipping}"
  fi

  # Aggregate the audit-chain heads into one digest. Per-family UUIDs stay out of a manifest
  # that lands in a bucket a court could subpoena; the aggregate still witnesses every head.
  chain_sql="select count(*) || ',' || coalesce(max(seq), 0) || ',' ||
    coalesce(encode(extensions.digest(coalesce(string_agg(family_id::text || ':' || seq || ':' || head_hash, '|' order by family_id), ''), 'sha256'), 'hex'), '')
    from public.family_chain;"
  if [[ -n "${DB_CONTAINER:-}" ]]; then
    chain_row="$(docker exec -e PGUSER -e PGPASSWORD -e PGDATABASE "$DB_CONTAINER" \
      psql -X -q -tA -d "$PGDATABASE" -c "$chain_sql")"
  else
    command -v psql >/dev/null || { echo "backup: psql not found for the family_chain manifest" >&2; exit 1; }
    chain_row="$(psql -X -q -tA -d "$PGDATABASE" -c "$chain_sql")"
  fi
  IFS=, read -r chain_families chain_seq chain_digest <<<"$chain_row"
  [[ -n "${chain_digest:-}" && ${#chain_digest} -eq 64 ]] || { echo "backup: could not read the family_chain head digest" >&2; exit 1; }

  manifest_tmp="${final}.manifest.json.tmp.$$"
  {
    printf '{\n'
    printf '  "v": 1,\n'
    printf '  "kind": "phone-diary-backup",\n'
    printf '  "artifact": "%s",\n' "$(basename -- "$final")"
    printf '  "bytes": %s,\n' "$BYTES"
    printf '  "sha256": "%s",\n' "$DIGEST"
    printf '  "created_at": "%s",\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    printf '  "family_chain": { "families": %s, "max_seq": %s, "head_digest": "%s" }\n' "$chain_families" "$chain_seq" "$chain_digest"
    printf '}\n'
  } >"$manifest_tmp"
  chmod 600 -- "$manifest_tmp"

  node "$worm_put" --key "backups/$(basename -- "$final")" --file "$final" --content-type application/octet-stream >/dev/null
  printf '%s  %s\n' "$DIGEST" "$(basename -- "$final")" |
    node "$worm_put" --key "backups/$(basename -- "$final").sha256" --stdin --content-type text/plain >/dev/null
  node "$worm_put" --key "backups/$(basename -- "$final").manifest.json" --file "$manifest_tmp" --content-type application/json >/dev/null
  rm -f -- "$manifest_tmp"
  manifest_tmp=""
fi

# Prune only after a successful, non-empty new artifact exists (and, when configured, after
# the off-host copy succeeded). Failures above leave older backups alone so a broken run
# never destroys recovery options.
find "$BACKUP_DIR" -maxdepth 1 -type f -name '*.dump.age' -mtime +30 -delete

echo "backup: wrote $final"
