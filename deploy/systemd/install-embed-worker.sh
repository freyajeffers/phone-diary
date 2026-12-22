#!/usr/bin/env bash
# Install the embedding worker as a sandboxed system unit (R12-SC-05).
#
# The worker used to be a user unit that ran from a checkout in $HOME with a
# service-role key in its environment: a credential that bypasses every policy in the
# schema, and a script the same uid could edit. Both are gone. What is installed here is
# owned by root, read by a DynamicUser, and presents a `pd_embed_worker` token that can
# reach two job functions and nothing else.
#
#   sudo deploy/systemd/install-embed-worker.sh              # install
#   sudo deploy/systemd/install-embed-worker.sh --dry-run    # say what it would do
#   sudo deploy/systemd/install-embed-worker.sh --uninstall
#
# Re-running it is the upgrade path: files are replaced, and /etc/phone-diary/embed.cred is
# never overwritten (it holds the deployed token, which is not something an install script
# can regenerate). The token is a systemd credential, not an environment variable: it is
# encrypted at rest (systemd-creds) and decrypted into the service's own tmpfs at start,
# while embed.env holds only the non-secret configuration.
set -euo pipefail

LIB_DIR=/usr/local/lib/phone-diary
UNIT_DIR=/etc/systemd/system
CONF_DIR=/etc/phone-diary
DOC_DIR=/usr/local/share/doc/phone-diary
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"

mode=install
for arg in "$@"; do
  case "$arg" in
    --dry-run) mode=dry-run ;;
    --uninstall) mode=uninstall ;;
    -h|--help)
      sed -n '2,18p' "$0" | sed 's/^# \{0,1\}//'
      exit 0
      ;;
    *)
      echo "install-embed-worker: unknown argument $arg" >&2
      exit 2
      ;;
  esac
done

say() { printf '%s\n' "$*"; }
run() {
  if [ "$mode" = dry-run ]; then
    say "would run: $*"
  else
    "$@"
  fi
}

# The sources have to exist before anything is promised. Checked in every mode, so
# `--dry-run` on a fresh checkout still says whether the tree is complete.
for source in \
  "$ROOT/tools/embed-events.mjs" \
  "$ROOT/tools/ops/embed-credential.mjs" \
  "$ROOT/tools/ops/worker-token.mjs" \
  "$ROOT/deploy/systemd/pd-embed.service" \
  "$ROOT/deploy/systemd/pd-embed.timer" \
  "$ROOT/docs/11-activity-search.md"; do
  [ -r "$source" ] || { echo "install-embed-worker: missing $source" >&2; exit 1; }
done

# LoadCredentialEncrypted= is only usable on a host whose systemd can decrypt (a host key
# at /var/lib/systemd/credential.secret, or TPM2). Where it cannot, the unit is installed
# with LoadCredential= instead and the credential file is plaintext 0600: still a
# credential in the service's tmpfs rather than its environment, but not sealed at rest.
UNIT_TEMPLATE="$ROOT/deploy/systemd/pd-embed.service"
if [ -e /var/lib/systemd/credential.secret ] || systemd-creds has-tpm2 2>/dev/null | grep -q '^partial$\|^yes$'; then
  credential_directive=LoadCredentialEncrypted
else
  credential_directive=LoadCredential
  [ "$mode" = dry-run ] || echo "install-embed-worker: no systemd credential key on this host: installing with LoadCredential= (plaintext credential, mode 0600)" >&2
fi

if [ "$mode" = uninstall ]; then
  [ "$(id -u)" -eq 0 ] || { echo "install-embed-worker: run as root" >&2; exit 1; }
  systemctl disable --now pd-embed.timer 2>/dev/null || true
  rm -f "$UNIT_DIR/pd-embed.service" "$UNIT_DIR/pd-embed.timer"
  rm -rf "$LIB_DIR"
  systemctl daemon-reload
  say "removed. $CONF_DIR/embed.cred and embed.env were left in place on purpose: one holds the token."
  exit 0
fi

if [ "$mode" = install ]; then
  [ "$(id -u)" -eq 0 ] || { echo "install-embed-worker: run as root (try --dry-run)" >&2; exit 1; }
fi

say "installing the embedder from $ROOT into $LIB_DIR"

# Root-owned, mode 0755 directories and 0644 files: nothing the worker runs can be edited by
# the worker, and the DynamicUser cannot write here at all.
run install -d -o root -g root -m 0755 "$LIB_DIR" "$LIB_DIR/ops" "$DOC_DIR"
run install -o root -g root -m 0644 "$ROOT/tools/embed-events.mjs" "$LIB_DIR/embed-events.mjs"
run install -o root -g root -m 0644 "$ROOT/tools/ops/embed-credential.mjs" "$LIB_DIR/ops/embed-credential.mjs"
run install -o root -g root -m 0644 "$ROOT/tools/ops/worker-token.mjs" "$LIB_DIR/ops/worker-token.mjs"
run install -o root -g root -m 0644 "$ROOT/docs/11-activity-search.md" "$DOC_DIR/11-activity-search.md"
if [ "$credential_directive" = LoadCredentialEncrypted ]; then
  run install -o root -g root -m 0644 "$UNIT_TEMPLATE" "$UNIT_DIR/pd-embed.service"
elif [ "$mode" = dry-run ]; then
  say "would install $UNIT_DIR/pd-embed.service with LoadCredential= (not Encrypted: no host key)"
else
  sed 's/^LoadCredentialEncrypted=/LoadCredential=/' "$UNIT_TEMPLATE" \
    | install -o root -g root -m 0644 /dev/stdin "$UNIT_DIR/pd-embed.service"
fi
run install -o root -g root -m 0644 "$ROOT/deploy/systemd/pd-embed.timer" "$UNIT_DIR/pd-embed.timer"

# Configuration, not secrets: 0750 directory, 0644 file, root-owned. systemd reads it as
# root and hands the values to the process, and there is nothing in it worth hiding.
run install -d -o root -g root -m 0750 "$CONF_DIR"
if [ -e "$CONF_DIR/embed.env" ]; then
  say "keeping the existing $CONF_DIR/embed.env"
elif [ "$mode" = dry-run ]; then
  say "would create $CONF_DIR/embed.env (mode 0644, no secret) with the URLs and model name"
else
  install -o root -g root -m 0644 /dev/null "$CONF_DIR/embed.env"
  cat >"$CONF_DIR/embed.env" <<'ENV'
# Configuration only. The worker token is the `embed-token` systemd credential
# ($CREDENTIALS_DIRECTORY/embed-token), installed as /etc/phone-diary/embed.cred.
PD_SUPABASE_URL=http://127.0.0.1:54321
PD_EMBED_URL=http://127.0.0.1:11434
PD_EMBED_MODEL=nomic-embed-text
ENV
  say "wrote $CONF_DIR/embed.env (no secret in it)"
fi

# The credential. 0600, root-owned, and written once: it is the deployed token, which this
# script cannot mint (that needs the project's JWT secret). `systemd-creds encrypt` seals it
# to this host (TPM2 + the host key when available), so a copy of the file is not a copy of
# the credential; the unit's LoadCredential= is what decrypts it.
CRED="$CONF_DIR/embed.cred"
if [ -e "$CRED" ]; then
  say "keeping the existing $CRED"
elif [ "$mode" = dry-run ]; then
  say "would create $CRED (mode 0600) for the 'embed-token' credential"
  [ "$credential_directive" = LoadCredentialEncrypted ] && say "  sealed with systemd-creds (this host can decrypt it)"
else
  umask 077
  install -o root -g root -m 0600 /dev/null "$CRED"
  say "wrote an empty $CRED"
fi

run systemctl daemon-reload
say
say "next, as root:"
say "  1. mint a token and install it into the credential (never into embed.env):"
if [ "$credential_directive" = LoadCredentialEncrypted ]; then
  say "       SUPABASE_JWT_SECRET=… node $LIB_DIR/ops/worker-token.mjs mint --role pd_embed_worker \\"
  say "         | systemd-creds encrypt --name=embed-token - $CONF_DIR/embed.cred"
  say "     (this host has a credential key, so the unit reads it with LoadCredentialEncrypted=)"
else
  say "       SUPABASE_JWT_SECRET=… node $LIB_DIR/ops/worker-token.mjs mint --role pd_embed_worker \\"
  say "         > $CONF_DIR/embed.cred"
  say "     (no host credential key here: the unit reads PLAINTEXT with LoadCredential=,"
  say "      so the file must be the raw token, not systemd-creds ciphertext)"
fi
say "  2. chown root:root $CRED && chmod 0600 $CRED"
say "  3. systemctl enable --now pd-embed.timer"
say "  4. journalctl -u pd-embed.service -n 20   # the first pass says what it embedded"
