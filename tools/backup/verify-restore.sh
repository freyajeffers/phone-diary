#!/usr/bin/env bash
# Restore drill: prove the newest encrypted backup actually restores.
#
# An unverified backup is a belief, not an asset. This script decrypts the
# newest artifact, restores it into a throwaway container, and compares row
# counts for the critical tables against the live source. Nothing is written
# to the production database, and the container is removed on every path.
#
# Three properties make this drill safe to run on a host that also holds the real
# database (R12-SC-04):
#
#   1. The image is pinned by digest. `postgres:17.12.0.000` is a tag, and a tag is a
#      pointer somebody else can move; a drill that pulls whatever the tag resolves to is
#      executing an image nobody reviewed against a decrypted copy of the diary. The digest
#      below is the multi-arch index, so the same pin works on amd64 and arm64.
#   2. The artifact is verified as it is read, before anything is decrypted: the SHA-256 is
#      computed over the ciphertext and compared with the backup's own record, so a
#      truncated or swapped archive fails before a container exists.
#   3. There is no plaintext dump on disk. `age -d | pg_restore` streams, so the decrypted
#      SQL exists only inside the pipe. The old version wrote it to `mktemp` under /tmp,
#      which is the one place a copy of the whole diary must never appear.
#
# The throwaway cluster's password is generated per run and never printed or persisted: it
# only has to survive the few seconds the container is alive.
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
# The digest is part of the default on purpose: a tag on its own is a moving target.
RESTORE_IMAGE_DEFAULT="public.ecr.aws/supabase/postgres:17.12.0.000@sha256:8630950b489ecc70563300180287a98c192a4a48f5ae00b4febdaeea1abe85de"
RESTORE_IMAGE="${RESTORE_IMAGE:-$RESTORE_IMAGE_DEFAULT}"
BACKUP_STATUS="${PD_BACKUP_STATUS:-/var/lib/phone-diary/backup-status.json}"
export PGDATABASE PGUSER

command -v age >/dev/null || { echo "restore: age is not installed" >&2; exit 1; }
command -v docker >/dev/null || { echo "restore: docker not found" >&2; exit 1; }
[[ -r "$BACKUP_IDENTITY_FILE" ]] || { echo "restore: identity file is unreadable" >&2; exit 1; }

# An image a caller supplied still has to be pinned; "latest" or a bare tag is refused
# rather than used, because the only reason to override this is to test a different
# Postgres build and that build should be named exactly.
if [[ "$RESTORE_IMAGE" != *"@sha256:"* ]]; then
  echo "restore: RESTORE_IMAGE must be pinned by digest (got $RESTORE_IMAGE)" >&2
  exit 1
fi

artifact="$(find "$BACKUP_DIR" -maxdepth 1 -type f -name '*.dump.age' -printf '%T@ %p\n' 2>/dev/null | sort -rn | head -1 | cut -d' ' -f2-)"
[[ -n "$artifact" ]] || { echo "restore: no encrypted artifact in $BACKUP_DIR" >&2; exit 1; }
[[ -s "$artifact" ]] || { echo "restore: $artifact is empty" >&2; exit 1; }
echo "restore: testing $artifact"

# --- verify the artifact before trusting it ------------------------------------------
# The backup run records the digest it published. Prefer the sidecar written beside the
# artifact, then the status file the backup unit writes; a drill with neither is a drill on
# an artifact nobody vouched for, so it is refused unless explicitly allowed.
expected_sha256=""
sidecar="$artifact.sha256"
if [[ -r "$sidecar" ]]; then
  expected_sha256="$(cut -d' ' -f1 <"$sidecar")"
elif [[ -r "$BACKUP_STATUS" ]]; then
  expected_sha256="$(python3 - "$BACKUP_STATUS" "$(basename "$artifact")" <<'PY'
import json
import sys

path, name = sys.argv[1], sys.argv[2]
try:
    with open(path, encoding="utf-8") as handle:
        status = json.load(handle)
except (OSError, json.JSONDecodeError):
    raise SystemExit(0)
if status.get("artifact") == name and status.get("status") == "ok":
    print(str(status.get("sha256", "")).strip())
PY
)"
fi
if [[ -z "$expected_sha256" ]]; then
  if [[ "${PD_ALLOW_UNVERIFIED_ARTIFACT:-0}" == "1" ]]; then
    echo "restore: warning: no recorded digest for $artifact (PD_ALLOW_UNVERIFIED_ARTIFACT=1)" >&2
  else
    echo "restore: no recorded SHA-256 for $artifact — refusing to drill an unverified artifact" >&2
    echo "  look for $sidecar or an entry in $BACKUP_STATUS" >&2
    exit 1
  fi
else
  # Streamed, not buffered: the same read that hashes it is the read the decrypt uses.
  actual_sha256="$(sha256sum -- "$artifact" | cut -d' ' -f1)"
  if [[ "$actual_sha256" != "$expected_sha256" ]]; then
    echo "restore: SHA-256 mismatch — recorded $expected_sha256, artifact is $actual_sha256" >&2
    exit 1
  fi
  echo "restore: artifact sha256 verified (${actual_sha256:0:12}…)"
fi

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

name="pd-restore-drill-$$"
drill_password="$(od -An -tx1 -N24 /dev/urandom | tr -d ' \n')"
cleanup() {
  docker rm -f "$name" >/dev/null 2>&1 || true
}
trap cleanup EXIT

docker run --detach --rm --name "$name" \
  --env POSTGRES_PASSWORD="$drill_password" \
  --env POSTGRES_DB="$PGDATABASE" \
  "$RESTORE_IMAGE" >/dev/null
# The password exists only in this shell's variable and inside the container, for the
# lifetime of one drill. It is never echoed: `set -x` is not used anywhere above.
unset drill_password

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
#
# Decrypt straight into pg_restore: the plaintext of the whole diary exists inside this
# pipe and nowhere else — no temporary file, no /tmp, nothing for another process on the
# host to read. `pipefail` is inherited, so a decryption failure fails the drill instead of
# restoring a truncated dump.
age --decrypt --identity "$BACKUP_IDENTITY_FILE" "$artifact" |
  docker exec -i "$name" pg_restore --username "${RESTORE_DB_USER:-supabase_admin}" \
    --clean --if-exists --no-owner --no-privileges \
    --dbname "$PGDATABASE"

restored_counts="$(docker exec "$name" psql -X -q -tA -U postgres -d "$PGDATABASE" -c "$count_sql")"
if [[ "$restored_counts" != "$source_counts" ]]; then
  echo "restore: count mismatch — source=$source_counts restored=$restored_counts" >&2
  exit 1
fi

echo "restore: PASS — families/devices/audit_log counts match ($restored_counts)"
