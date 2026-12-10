#!/usr/bin/env bash
# Encrypted off-host copy of the secrets the database cannot restore.
#
# The nightly dump restores the data. It does not restore three things that make
# the data usable:
#
#   * the Ed25519 policy-signing private key — without it no new policy can be
#     signed, and every phone refuses an unsigned policy;
#   * the break-glass KEK (`app.breakglass_kek`) — without it the sealed seeds in
#     device_breakglass_keys cannot be opened and offline lift stops working;
#   * the family-deletion receipt key (`app.deletion_receipt_key`) — without it a
#     stored receipt answers 503 instead of verifying.
#
# They live in an operator-owned directory (the "vault"), which this script
# archives and encrypts with the same age recipient as the database dump, into
# the same BACKUP_DIR, so one restore drill has one source of truth.
#
# The archive is a tar of the directory, encrypted whole: filenames inside can be
# ordinary. It is pruned far more slowly than the dumps, because a key that is
# still accepted by a phone in the field is needed for as long as that phone is.
set -euo pipefail
umask 077

BACKUP_ENV="${BACKUP_ENV:-/etc/phone-diary/backup.env}"
if [[ ! -r "$BACKUP_ENV" ]]; then
  echo "secrets-backup: cannot read config $BACKUP_ENV" >&2
  exit 1
fi
set -a
# shellcheck disable=SC1090
. "$BACKUP_ENV"
set +a

: "${BACKUP_DIR:?BACKUP_DIR must be set in $BACKUP_ENV}"
: "${BACKUP_AGE_PUBLIC_KEY:?BACKUP_AGE_PUBLIC_KEY must be set in $BACKUP_ENV}"
: "${BACKUP_SECRETS_DIR:?BACKUP_SECRETS_DIR must name the vault directory}"

command -v age >/dev/null || { echo "secrets-backup: age is not installed" >&2; exit 1; }
[[ -d "$BACKUP_SECRETS_DIR" ]] || { echo "secrets-backup: $BACKUP_SECRETS_DIR is not a directory" >&2; exit 1; }

# An empty vault is a configuration mistake, not a backup: archiving nothing and
# reporting success is how a deployment discovers on recovery day that the key
# it needed was never in the directory it was told to watch.
if [[ -z "$(find "$BACKUP_SECRETS_DIR" -type f -print -quit)" ]]; then
  echo "secrets-backup: $BACKUP_SECRETS_DIR contains no files; refusing to write an empty archive" >&2
  exit 1
fi

mkdir -p -- "$BACKUP_DIR"
stamp="$(date -u +%Y%m%dT%H%M%SZ)"
tmp="$BACKUP_DIR/.pending-keys-$stamp-$$.tar.age"
final="$BACKUP_DIR/pd-keys-$stamp.tar.age"
trap 'rm -f -- "$tmp"' EXIT

# -C the parent and archive the directory by name, so extraction recreates the
# tree rather than spraying files into the current directory.
tar -czf - -C "$(dirname "$BACKUP_SECRETS_DIR")" "$(basename "$BACKUP_SECRETS_DIR")" \
  | age --recipient "$BACKUP_AGE_PUBLIC_KEY" --output "$tmp"
chmod 600 -- "$tmp"
[[ -s "$tmp" ]] || { echo "secrets-backup: empty artifact, refusing to publish" >&2; exit 1; }

mv -- "$tmp" "$final"
trap - EXIT

# Keys outlive the data they protect: a phone still accepts a key that was
# active when it was built. Keep a year.
find "$BACKUP_DIR" -maxdepth 1 -type f -name '*.tar.age' -mtime +365 -delete

echo "secrets-backup: wrote $final"
