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
# Re-running it is the upgrade path: files are replaced, and /etc/phone-diary/embed.env is
# never overwritten (it holds the deployed token, which is not something an install script
# can regenerate).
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

if [ "$mode" = uninstall ]; then
  [ "$(id -u)" -eq 0 ] || { echo "install-embed-worker: run as root" >&2; exit 1; }
  systemctl disable --now pd-embed.timer 2>/dev/null || true
  rm -f "$UNIT_DIR/pd-embed.service" "$UNIT_DIR/pd-embed.timer"
  rm -rf "$LIB_DIR"
  systemctl daemon-reload
  say "removed. $CONF_DIR/embed.env was left in place on purpose: it holds the token."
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
run install -o root -g root -m 0644 "$ROOT/deploy/systemd/pd-embed.service" "$UNIT_DIR/pd-embed.service"
run install -o root -g root -m 0644 "$ROOT/deploy/systemd/pd-embed.timer" "$UNIT_DIR/pd-embed.timer"

# The environment file. 0750 directory, 0600 file, root-owned: systemd reads it as root and
# hands the values to the process, so the worker itself never needs to open it.
run install -d -o root -g root -m 0750 "$CONF_DIR"
if [ -e "$CONF_DIR/embed.env" ]; then
  say "keeping the existing $CONF_DIR/embed.env"
elif [ "$mode" = dry-run ]; then
  say "would create $CONF_DIR/embed.env (mode 0600) with PD_EMBED_WORKER_TOKEN= left for you to fill"
else
  umask 077
  # Created by install(1) so the mode is right before a byte is written, then filled.
  install -o root -g root -m 0600 /dev/null "$CONF_DIR/embed.env"
  cat >"$CONF_DIR/embed.env" <<'ENV'
# The embedder presents this token, minted on this host:
#   SUPABASE_JWT_SECRET=… node /usr/local/lib/phone-diary/ops/worker-token.mjs \
#     mint --role pd_embed_worker
# It opens two job functions. It is not the service-role key and the worker refuses that
# key by name (R12-SC-05).
PD_EMBED_WORKER_TOKEN=
PD_SUPABASE_URL=http://127.0.0.1:54321
PD_EMBED_URL=http://127.0.0.1:11434
PD_EMBED_MODEL=nomic-embed-text
ENV
  chmod 0600 "$CONF_DIR/embed.env"
  say "wrote $CONF_DIR/embed.env — set PD_EMBED_WORKER_TOKEN before enabling the timer"
fi

run systemctl daemon-reload
say
say "next, as root:"
say "  1. mint a token and put it in $CONF_DIR/embed.env"
say "  2. systemctl enable --now pd-embed.timer"
say "  3. journalctl -u pd-embed.service -n 20   # the first pass says what it embedded"
