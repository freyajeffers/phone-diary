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
#   2. The artifact is verified as it is read, and the read that verifies it is the read
#      that restores it: the SHA-256 is computed over the ciphertext while the same bytes
#      stream into `age -d | pg_restore`, and the restore is only accepted when the digest
#      matches the backup's own record. A pre-pass `sha256sum` would leave a window in
#      which the file changes between the check and the use; a digest checked only
#      afterwards would restore corrupted bytes before noticing.
#   3. There is no plaintext dump on disk. `age -d | pg_restore` streams, so the decrypted
#      SQL exists only inside the pipe. The old version wrote it to `mktemp` under /tmp,
#      which is the one place a copy of the whole diary must never appear.
#
# Exit codes are part of the interface, because a timer-driven drill's failure is read by
# a machine before it is read by a person:
#
#   0   the artifact verified and restored with matching counts
#   1   the drill could not run, or the restore/count comparison failed
#   65  the artifact's SHA-256 does not match the digest recorded at backup time
#       (EX_DATAERR; the message names the artifact and both digests)
#
# The throwaway cluster's password is generated per run and never printed or persisted: it
# only has to survive the few seconds the container is alive.
set -euo pipefail
umask 077

BACKUP_ENV="${BACKUP_ENV:-/etc/phone-diary/backup.env}"
# The streaming digest helper lives beside this script (installed into the same directory
# as /usr/local/bin/verify-restore.sh in production).
BACKUP_LIB_DIR="${BACKUP_LIB_DIR:-$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)}"
if [[ ! -r "$BACKUP_LIB_DIR/integrity.sh" ]]; then
  echo "restore: cannot read $BACKUP_LIB_DIR/integrity.sh (set BACKUP_LIB_DIR)" >&2
  exit 1
fi
# shellcheck source=integrity.sh
. "$BACKUP_LIB_DIR/integrity.sh"
if [[ ! -r "$BACKUP_ENV" ]]; then
  echo "restore: cannot read config $BACKUP_ENV" >&2
  exit 1
fi
set -a
# shellcheck disable=SC1090
. "$BACKUP_ENV"
set +a

: "${BACKUP_DIR:?BACKUP_DIR must be set in $BACKUP_ENV}"
: "${PGDATABASE:=postgres}"
: "${PGUSER:=postgres}"
# The digest is part of the default on purpose: a tag on its own is a moving target.
RESTORE_IMAGE_DEFAULT="public.ecr.aws/supabase/postgres:17.12.0.000@sha256:8630950b489ecc70563300180287a98c192a4a48f5ae00b4febdaeea1abe85de"
RESTORE_IMAGE="${RESTORE_IMAGE:-$RESTORE_IMAGE_DEFAULT}"
BACKUP_STATUS="${PD_BACKUP_STATUS:-/var/lib/phone-diary/backup-status.json}"
# PD_RESTORE_DRY_STREAM=1 stops the drill after the streamed verification of the artifact:
# no container is started, nothing is restored, and no age identity is needed (the
# ciphertext digest is what is checked). It exists so the verification half can be
# exercised on a host without docker, and against a multi-gigabyte artifact, without
# pretending a restore happened.
DRY_STREAM="${PD_RESTORE_DRY_STREAM:-0}"
export PGDATABASE PGUSER

command -v age >/dev/null || { echo "restore: age is not installed" >&2; exit 1; }
if [[ "$DRY_STREAM" == "1" ]]; then
  : # verification only: no docker, no identity, no restore
else
  : "${BACKUP_IDENTITY_FILE:?BACKUP_IDENTITY_FILE must be set in $BACKUP_ENV}"
  command -v docker >/dev/null || { echo "restore: docker not found" >&2; exit 1; }
  [[ -r "$BACKUP_IDENTITY_FILE" ]] || { echo "restore: identity file is unreadable" >&2; exit 1; }
fi

# An image a caller supplied still has to be pinned; "latest" or a bare tag is refused
# rather than used, because the only reason to override this is to test a different
# Postgres build and that build should be named exactly.
if [[ "$RESTORE_IMAGE" != *"@sha256:"* ]]; then
  echo "restore: RESTORE_IMAGE must be pinned by digest (got $RESTORE_IMAGE)" >&2
  exit 1
fi

artifact="${1:-}"
if [[ -n "$artifact" ]]; then
  # The incident runbook names the artifact explicitly
  # (`verify-restore.sh <artifact.dump.age>`); an argument is also what a test uses to
  # point the drill at a deliberately corrupted copy without moving the real backups.
  [[ -f "$artifact" ]] || { echo "restore: $artifact is not a file" >&2; exit 1; }
else
  artifact="$(find "$BACKUP_DIR" -maxdepth 1 -type f -name '*.dump.age' -printf '%T@ %p\n' 2>/dev/null | sort -rn | head -1 | cut -d' ' -f2-)"
  [[ -n "$artifact" ]] || { echo "restore: no encrypted artifact in $BACKUP_DIR" >&2; exit 1; }
fi
[[ -s "$artifact" ]] || { echo "restore: $artifact is empty" >&2; exit 1; }
artifact_bytes="$(stat -c %s -- "$artifact")"
echo "restore: testing $artifact ($artifact_bytes bytes)"

# --- what the backup recorded about this artifact ------------------------------------
# The backup run records the digest it published in three places, in order of how close
# each is to the artifact: the sidecar written beside it, the zero-PII manifest shipped
# with it, and the status file the backup unit writes. A drill with none of them is a
# drill on an artifact nobody vouched for, so it is refused unless explicitly allowed.
expected_sha256=""
expected_bytes=""
recorded_by=""
sidecar="$artifact.sha256"
if [[ -r "$sidecar" ]]; then
  expected_sha256="$(cut -d' ' -f1 <"$sidecar" | tr -d '[:space:]')"
  recorded_by="$sidecar"
elif [[ -r "$artifact.manifest.json" || -r "$BACKUP_STATUS" ]]; then
  # One reader for both documents: a manifest carries the artifact's own digest, the
  # status file carries the digest of the run that produced it. Both are read as data,
  # never sourced.
  read -r expected_sha256 expected_bytes recorded_by < <(
    BACKUP_STATUS="$BACKUP_STATUS" MANIFEST="$artifact.manifest.json" \
      ARTIFACT_NAME="$(basename -- "$artifact")" python3 - <<'PY'
import json
import os
import sys

name = os.environ["ARTIFACT_NAME"]
for path, matches in (
    (os.environ["MANIFEST"], lambda doc: doc.get("artifact") == name),
    (
        os.environ["BACKUP_STATUS"],
        lambda doc: doc.get("artifact") == name and doc.get("status") == "ok",
    ),
):
    try:
        with open(path, encoding="utf-8") as handle:
            doc = json.load(handle)
    except (OSError, json.JSONDecodeError, AttributeError):
        continue
    if not isinstance(doc, dict) or not matches(doc):
        continue
    digest = str(doc.get("sha256", "")).strip()
    if digest:
        print(digest, doc.get("bytes", ""), path)
        sys.exit(0)
PY
  )
fi
if [[ -z "$expected_sha256" ]]; then
  if [[ "${PD_ALLOW_UNVERIFIED_ARTIFACT:-0}" == "1" ]]; then
    echo "restore: warning: no recorded digest for $artifact (PD_ALLOW_UNVERIFIED_ARTIFACT=1)" >&2
  else
    echo "restore: no recorded SHA-256 for $artifact — refusing to drill an unverified artifact" >&2
    echo "  look for $sidecar, $artifact.manifest.json or an entry in $BACKUP_STATUS" >&2
    exit 1
  fi
else
  [[ "$expected_sha256" =~ ^[0-9a-f]{64}$ ]] || {
    echo "restore: $recorded_by records '$expected_sha256', which is not a SHA-256" >&2
    exit 1
  }
  # A digest vouches for content, not for length: an artifact whose size disagrees with
  # the record is the wrong file even before it is read, and saying so now is cheaper
  # than a container later.
  if [[ -n "$expected_bytes" && "$expected_bytes" =~ ^[0-9]+$ && "$expected_bytes" != "$artifact_bytes" ]]; then
    echo "restore: SIZE MISMATCH for $artifact — recorded $expected_bytes bytes in $recorded_by, artifact is $artifact_bytes bytes" >&2
    echo "  the artifact was truncated or replaced after the backup recorded it" >&2
    exit 1
  fi
  echo "restore: digest on record from $recorded_by (${expected_sha256:0:12}…)"
fi

# --- dry stream: verify the artifact's digest, restore nothing -----------------------
if [[ "$DRY_STREAM" == "1" ]]; then
  dry_rc=0
  if [[ -n "$expected_sha256" ]]; then
    stream_verified "$artifact" "$expected_sha256" >/dev/null || dry_rc=$?
  else
    stream_sha256 "$artifact" >/dev/null || dry_rc=$?
  fi
  if [[ "$dry_rc" -eq "$STREAM_MISMATCH" ]]; then
    echo "restore: SHA-256 MISMATCH for $artifact" >&2
    echo "  recorded at backup time: $expected_sha256 ($recorded_by)" >&2
    echo "  digest of the artifact now: $(stream_sha256 "$artifact")" >&2
    exit "$STREAM_MISMATCH"
  fi
  [[ "$dry_rc" -eq 0 ]] || { echo "restore: reading $artifact failed (exit $dry_rc)" >&2; exit 1; }
  echo "restore: DRY STREAM PASS — $artifact verified, nothing restored"
  exit 0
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
# The image needs a moment after the marker before its DDL settles. The pause is
# configurable so a fixture test does not spend it; on a real deployment it stays 15s.
sleep "${RESTORE_BOOTSTRAP_SETTLE_SECONDS:-15}"

# The Supabase image bootstraps its own auth/storage/graphql schemas and makes
# `postgres` a non-superuser. `supabase_admin` is its superuser; without it the
# restore hits "permission denied" on nearly every Supabase-owned object.
# --clean/--if-exists lets the dump replace the throwaway container's bootstrap
# objects. This is a disposable container, so destroying its contents is safe.
#
# Decrypt straight into pg_restore: the plaintext of the whole diary exists inside this
# pipe and nowhere else — no temporary file, no /tmp, nothing for another process on the
# host to read.
#
# The bytes are read once. `stream_verified` tees them to the hasher while the same pipe
# feeds age and pg_restore, so a mid-stream flip, a truncation or a short artifact is
# caught by the digest over exactly the bytes that were restored, not by a pre-pass over
# bytes that may since have changed.
restore_rc=0
if [[ -n "$expected_sha256" ]]; then
  stream_verified "$artifact" "$expected_sha256" \
    age --decrypt --identity "$BACKUP_IDENTITY_FILE" - |
    docker exec -i "$name" pg_restore --username "${RESTORE_DB_USER:-supabase_admin}" \
      --clean --if-exists --no-owner --no-privileges \
      --dbname "$PGDATABASE" || restore_rc=$?
  if [[ "$restore_rc" -eq "$STREAM_MISMATCH" ]]; then
    # The helper runs in the left-hand subshell of the pipe, so its variables do not
    # reach this shell; one bounded extra pass names the digest for the operator.
    actual_sha256="$(stream_sha256 "$artifact")"
    if [[ "$actual_sha256" != "$expected_sha256" ]]; then
      echo "restore: SHA-256 MISMATCH for $artifact" >&2
      echo "  recorded at backup time: $expected_sha256 ($recorded_by)" >&2
      echo "  digest of the artifact now: $actual_sha256" >&2
      echo "  the artifact was corrupted or truncated after the backup; the restore is not trusted" >&2
      exit "$STREAM_MISMATCH"
    fi
    echo "restore: decrypt/pg_restore failed (exit $restore_rc) on an intact artifact (sha256 ${actual_sha256:0:12}…)" >&2
    exit 1
  fi
  if [[ "$restore_rc" -ne 0 ]]; then
    # The consumer died, so the stream may have been cut short and its digest is not
    # proof of anything. One more bounded pass over the whole file decides which
    # happened: a digest that differs from the record means the artifact itself is bad
    # (report that, with the artifact named); a digest that matches means the artifact is
    # intact and the failure was in decryption or the restore.
    actual_sha256="$(stream_sha256 "$artifact")"
    if [[ "$actual_sha256" != "$expected_sha256" ]]; then
      echo "restore: SHA-256 MISMATCH for $artifact" >&2
      echo "  recorded at backup time: $expected_sha256 ($recorded_by)" >&2
      echo "  digest of the artifact now: $actual_sha256" >&2
      echo "  the artifact was corrupted or truncated after the backup; the restore is not trusted" >&2
      exit "$STREAM_MISMATCH"
    fi
    echo "restore: decrypt/pg_restore failed (exit $restore_rc) on an intact artifact (sha256 ${actual_sha256:0:12}…)" >&2
    exit 1
  fi
  echo "restore: artifact sha256 verified over the restored stream (${expected_sha256:0:12}…)"
else
  age --decrypt --identity "$BACKUP_IDENTITY_FILE" "$artifact" |
    docker exec -i "$name" pg_restore --username "${RESTORE_DB_USER:-supabase_admin}" \
      --clean --if-exists --no-owner --no-privileges \
      --dbname "$PGDATABASE"
fi

restored_counts="$(docker exec "$name" psql -X -q -tA -U postgres -d "$PGDATABASE" -c "$count_sql")"
if [[ "$restored_counts" != "$source_counts" ]]; then
  echo "restore: count mismatch — source=$source_counts restored=$restored_counts" >&2
  exit 1
fi

echo "restore: PASS — families/devices/audit_log counts match ($restored_counts)"
