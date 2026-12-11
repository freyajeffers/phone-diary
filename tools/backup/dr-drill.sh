#!/usr/bin/env bash
# Quarterly disaster-recovery drill: restore from the off-host backups and prove
# the result is usable, not merely present.
#
# A restore that ends at "pg_restore exited 0" says the dump parsed. It does not
# say the audit chain survived, that a parent still sees only their own family,
# that the signing key in the vault matches the one the phones pinned, or that
# the break-glass seeds can still be opened. Those are the things that turn a
# recovered database into a working deployment, and each of them fails quietly.
#
# The drill:
#
#   1. decrypts the newest database dump and restores it into a throwaway
#      container (the production database is only ever read);
#   2. compares families/devices/audit_log against the live source, because a
#      restore of the wrong night looks exactly like a restore;
#   3. recomputes every family's audit chain and requires zero broken links;
#   4. probes RLS on the restored data as a real parent, and requires that the
#      other family's phones are invisible;
#   5. opens the vault (the newest keys archive, or DRILL_SECRETS_DIR), checks
#      the Ed25519 private key against the active row in signing_keys and signs
#      a fixed message with it, and decrypts a stored break-glass seed with the
#      KEK to prove the offline path works;
#   6. optionally boots the portal against the restored database and fetches a
#      page, which is the RTO measurement: stop when the page renders.
#
# Everything is timed. RTO_SECONDS (default 1800) is the ceiling, and the drill
# fails when the clock passes it — not when the script finishes.
#
# Usage:
#   tools/backup/dr-drill.sh --dry-run     # validate config and list the plan
#   tools/backup/dr-drill.sh               # run it
#   DRILL_PORTAL=1 tools/backup/dr-drill.sh
#
# Config comes from BACKUP_ENV (default /etc/phone-diary/backup.env) and never
# from arguments, so an identity path or a passphrase cannot end up in shell
# history or in `ps`.
set -euo pipefail
umask 077

BACKUP_ENV="${BACKUP_ENV:-/etc/phone-diary/backup.env}"
DRY_RUN=0
for arg in "$@"; do
  case "$arg" in
    --dry-run) DRY_RUN=1 ;;
    --help|-h)
      sed -n '2,40p' "$0" | sed 's/^# \{0,1\}//'
      exit 0
      ;;
    *)
      echo "drill: unknown argument $arg" >&2
      exit 2
      ;;
  esac
done

if [[ ! -r "$BACKUP_ENV" ]]; then
  echo "drill: cannot read config $BACKUP_ENV" >&2
  exit 1
fi
set -a
# shellcheck disable=SC1090
. "$BACKUP_ENV"
set +a

: "${BACKUP_DIR:?BACKUP_DIR must be set in $BACKUP_ENV}"
: "${BACKUP_IDENTITY_FILE:?BACKUP_IDENTITY_FILE must be set in $BACKUP_ENV}"
: "${PGDATABASE:=postgres}"
RTO_SECONDS="${RTO_SECONDS:-1800}"
RESTORE_IMAGE="${RESTORE_IMAGE:-public.ecr.aws/supabase/postgres:17.12.0.000}"
RESTORE_BOOTSTRAP="${RESTORE_BOOTSTRAP:-auto}"
DRILL_SECRETS_DIR="${DRILL_SECRETS_DIR:-}"
DRILL_SIGNING_KEY="${DRILL_SIGNING_KEY:-policy-signing.pem}"
DRILL_BREAKGLASS_KEK_FILE="${DRILL_BREAKGLASS_KEK_FILE:-breakglass.kek}"
DRILL_PORTAL="${DRILL_PORTAL:-0}"
DRILL_KEEP="${DRILL_KEEP:-0}"

started=$SECONDS
stage_started=$SECONDS
work="$(mktemp -d "${TMPDIR:-/tmp}/pd-drill.XXXXXX")"
name="pd-drill-$$"
portal_pid=""
postgrest_name="pd-drill-postgrest-$$"
container_started=0

log()  { printf '%s\n' "$*"; }
step() { stage_started=$SECONDS; log ""; log "== $*"; }
elapsed() { echo "$((SECONDS - started))s"; }

fail() {
  log "FAIL  $*  (at $(elapsed))" >&2
  exit 1
}

cleanup() {
  [[ -n "$portal_pid" ]] && kill "$portal_pid" >/dev/null 2>&1 || true
  # A dry run never started anything, so it must not call docker at all: that is
  # what makes "nothing was restored" true rather than merely reported.
  if [[ "$container_started" == "1" ]]; then
    docker rm -f "$postgrest_name" >/dev/null 2>&1 || true
    if [[ "$DRILL_KEEP" == "1" ]]; then
      log "kept  $name and $work for inspection"
      return
    fi
    docker rm -f "$name" >/dev/null 2>&1 || true
  fi
  rm -rf -- "$work"
}
trap cleanup EXIT

# ---------------------------------------------------------------------------
# preflight
# ---------------------------------------------------------------------------
step "preflight"

command -v age >/dev/null || fail "age is not installed"
command -v docker >/dev/null || fail "docker is not found"
[[ -r "$BACKUP_IDENTITY_FILE" ]] || fail "identity file is unreadable"

dump="$(find "$BACKUP_DIR" -maxdepth 1 -type f -name '*.dump.age' -printf '%T@ %p\n' 2>/dev/null | sort -rn | head -1 | cut -d' ' -f2-)"
[[ -n "$dump" ]] || fail "no encrypted database dump in $BACKUP_DIR"

keys_archive=""
if [[ -z "$DRILL_SECRETS_DIR" ]]; then
  keys_archive="$(find "$BACKUP_DIR" -maxdepth 1 -type f -name '*.tar.age' -printf '%T@ %p\n' 2>/dev/null | sort -rn | head -1 | cut -d' ' -f2-)"
  [[ -n "$keys_archive" ]] || fail "no keys archive in $BACKUP_DIR and DRILL_SECRETS_DIR is unset"
else
  [[ -d "$DRILL_SECRETS_DIR" ]] || fail "DRILL_SECRETS_DIR=$DRILL_SECRETS_DIR is not a directory"
fi

log "dump     $(basename "$dump") ($(du -h "$dump" | cut -f1), $(( ( $(date +%s) - $(stat -c %Y "$dump") ) / 3600 ))h old)"
log "vault    ${keys_archive:+$(basename "$keys_archive")}${DRILL_SECRETS_DIR:+$DRILL_SECRETS_DIR}"
log "restore  $RESTORE_IMAGE into throwaway container $name"
log "RTO      ${RTO_SECONDS}s"

if [[ "$DRY_RUN" == "1" ]]; then
  log ""
  log "plan:"
  log "  1  decrypt and restore the dump"
  log "  2  compare families/devices/audit_log with the live source"
  log "  3  verify_audit_chain over every family (0 broken links)"
  log "  4  RLS probe as a real parent (other family invisible)"
  log "  5  signing key matches signing_keys, signs; break-glass seed opens"
  log "  6  portal boot${DRILL_PORTAL:+ (DRILL_PORTAL=$DRILL_PORTAL)}"
  log ""
  log "DRY RUN: configuration is complete; nothing was restored"
  exit 0
fi

dpsql() { docker exec -i "$name" psql -X -q -tA -U "$restore_user" -d "$PGDATABASE" "$@"; }

# ---------------------------------------------------------------------------
# 1. restore
# ---------------------------------------------------------------------------
step "restore"
plain="$work/restore.dump"
age --decrypt --identity "$BACKUP_IDENTITY_FILE" --output "$plain" "$dump" \
  || fail "decryption failed"
[[ -s "$plain" ]] || fail "decryption produced an empty dump"

# A password rather than POSTGRES_HOST_AUTH_METHOD=trust: the portal stage has to
# reach this database over TCP (PostgREST runs in its own container), and the
# throwaway server should still be a server with authentication.
db_password="$(openssl rand -hex 16)"
docker run --detach --rm --name "$name" \
  --env POSTGRES_PASSWORD="$db_password" \
  --env POSTGRES_DB="$PGDATABASE" \
  -p "${DRILL_DB_PORT:-3098}:5432" \
  "$RESTORE_IMAGE" >/dev/null
container_started=1

ready=0
for _ in $(seq 1 90); do
  # Two successes in a row: initdb runs a temporary server on the same socket,
  # and one lucky connection is not a database that will stay up.
  if docker exec "$name" pg_isready -U postgres -d "$PGDATABASE" >/dev/null 2>&1; then
    sleep 1
    if docker exec "$name" pg_isready -U postgres -d "$PGDATABASE" >/dev/null 2>&1; then
      ready=1
      break
    fi
  fi
  sleep 1
done
[[ "$ready" == "1" ]] || fail "throwaway database never became ready"

if [[ -z "${RESTORE_DB_USER:-}" ]]; then
  if [[ "$(docker exec "$name" psql -X -q -tA -U postgres -d "$PGDATABASE" \
        -c "select count(*) from pg_roles where rolname = 'supabase_admin'" 2>/dev/null || echo 0)" == "1" ]]; then
    restore_user=supabase_admin
  else
    restore_user=postgres
  fi
else
  restore_user="$RESTORE_DB_USER"
fi

# The Supabase image bootstraps auth/storage/graphql after pg_isready turns
# true, and restoring at that instant races the bootstrap. Wait for its marker
# when it has one; a plain image has none and does not need to.
if [[ "$RESTORE_BOOTSTRAP" != "none" ]]; then
  for _ in $(seq 1 60); do
    ready="$(dpsql -c "select to_regclass('supabase_migrations.schema_migrations') is not null" 2>/dev/null || true)"
    [[ "$ready" == "t" ]] && { sleep 10; break; }
    sleep 1
  done
fi

# A fresh cluster has none of the application roles, and the policies in the
# dump name them ("to authenticated"), so the restore cannot recreate the schema
# without them. On a real recovery the new database is built by the migrations
# first — which create these three — and the dump is applied on top.
roles_sql="do \$\$ begin
  if not exists (select 1 from pg_roles where rolname = 'anon') then
    create role anon nologin noinherit;
  end if;
  if not exists (select 1 from pg_roles where rolname = 'authenticated') then
    create role authenticated nologin noinherit;
  end if;
  if not exists (select 1 from pg_roles where rolname = 'service_role') then
    create role service_role nologin noinherit bypassrls;
  end if;
  if not exists (select 1 from pg_roles where rolname = 'app_owner') then
    create role app_owner nologin noinherit;
  end if;
end \$\$;"
dpsql -c "$roles_sql" >/dev/null || fail "could not create the application roles the dump expects"

# Privileges are restored, not dropped: the grant floor is part of what makes a
# deployment work, and the RLS probe below has to run as a role that can actually
# select — otherwise "permission denied" would look like isolation.
docker exec -i "$name" pg_restore --username "$restore_user" \
  --clean --if-exists --no-owner \
  --dbname "$PGDATABASE" < "$plain" || fail "pg_restore failed"
log "restored in $((SECONDS - stage_started))s"

# ---------------------------------------------------------------------------
# 2. counts
# ---------------------------------------------------------------------------
step "counts"
count_sql="select (select count(*) from public.families) || ',' ||
                  (select count(*) from public.devices) || ',' ||
                  (select count(*) from public.audit_log);"

if [[ -n "${DB_CONTAINER:-}" ]]; then
  source_counts="$(docker exec -e PGUSER -e PGPASSWORD -e PGDATABASE \
    "$DB_CONTAINER" psql -X -q -tA -d "$PGDATABASE" -c "$count_sql")"
else
  command -v psql >/dev/null || fail "psql not found and DB_CONTAINER is unset"
  source_counts="$(psql -X -q -tA -d "$PGDATABASE" -c "$count_sql")"
fi
restored_counts="$(dpsql -c "$count_sql")"
[[ -n "$source_counts" && -n "$restored_counts" ]] || fail "could not read counts"
[[ "$source_counts" == "$restored_counts" ]] \
  || fail "count mismatch: source=$source_counts restored=$restored_counts"
log "families,devices,audit_log = $restored_counts"

# ---------------------------------------------------------------------------
# 3. audit chain
# ---------------------------------------------------------------------------
step "audit chain"
# verify_audit_chain returns {entries, broken} per family; a single broken link
# means the restore lost or reordered an audit row, and the chain is the reason
# the log can be trusted at all.
broken="$(dpsql -c "select count(*) from public.families f
                     where (public.verify_audit_chain(f.id) ->> 'broken')::int <> 0")"
[[ "$broken" == "0" ]] || fail "$broken family audit chain(s) do not verify"
chained="$(dpsql -c "select coalesce(sum((public.verify_audit_chain(f.id) ->> 'entries')::int), 0)
                       from public.families f")"
log "verified every family chain; $chained audit entries intact"

# ---------------------------------------------------------------------------
# 4. RLS on restored data
# ---------------------------------------------------------------------------
step "row-level security"
parent="$(dpsql -c "select user_id from public.family_memberships
                     where role = 'owner' and status = 'active'
                     order by created_at limit 1")"
[[ -n "$parent" ]] || fail "no active owner in the restored data to probe with"

expected="$(dpsql -c "select count(*) from public.devices d
                       join public.family_memberships m on m.family_id = d.family_id
                      where m.user_id = '$parent'
                        and m.role = 'owner' and m.status = 'active'")"
# A probe that expects nothing proves nothing: an empty expectation would pass
# even if every policy had been dropped.
[[ "${expected:-0}" -gt 0 ]] || fail "the probe owner has no devices in the restored data"
total="$(dpsql -c "select count(*) from public.devices")"
visible="$(dpsql -c "begin;
  set local role authenticated;
  select set_config('request.jwt.claims', '{\"sub\":\"$parent\",\"role\":\"authenticated\"}', true);
  select count(*) from public.devices;
  rollback;" | tail -1)"

[[ "$visible" == "$expected" ]] \
  || fail "RLS leak: owner sees $visible devices, expected $expected"
if [[ "$total" -gt "$expected" ]]; then
  log "owner sees $visible of $total devices — the other family's are invisible"
else
  log "owner sees $visible of $total devices (single-family restore; isolation untested)"
fi

# ---------------------------------------------------------------------------
# 5. vault: signing key and break-glass KEK
# ---------------------------------------------------------------------------
step "vault"
vault="$work/vault"
mkdir -p "$vault"
chmod 700 "$vault"

if [[ -n "$keys_archive" ]]; then
  age --decrypt --identity "$BACKUP_IDENTITY_FILE" --output "$work/keys.tar" "$keys_archive" \
    || fail "keys archive did not decrypt"
  tar -xzf "$work/keys.tar" -C "$vault" || fail "keys archive did not extract"
  rm -f -- "$work/keys.tar"
  secrets_root="$(find "$vault" -maxdepth 1 -mindepth 1 -type d | head -1)"
  secrets_root="${secrets_root:-$vault}"
else
  secrets_root="$DRILL_SECRETS_DIR"
fi
[[ -d "$secrets_root" ]] || fail "the vault has no directory to read"

signing_key="$secrets_root/$DRILL_SIGNING_KEY"
[[ -r "$signing_key" ]] || fail "signing key $DRILL_SIGNING_KEY is not in the vault"

# The public half in the database is the one the phones were pinned to; the
# private half in the vault has to be its partner, or every phone refuses the
# next policy and the recovery is a silent one.
openssl pkey -in "$signing_key" -pubout -out "$work/signing.pub.pem" 2>/dev/null \
  || fail "the vault signing key is not a readable private key"
vault_fp="$(openssl pkey -pubin -in "$work/signing.pub.pem" -outform DER | sha256sum | cut -d' ' -f1)"
# Not COPY TO STDOUT: its text format escapes the PEM's newlines into literal
# \n sequences, and openssl then reads a one-line file it cannot parse.
dpsql -c "select public_key_pem from public.signing_keys where status = 'active'" \
  > "$work/db.pub.pem"
[[ -s "$work/db.pub.pem" ]] || fail "no active signing key in the restored database"
db_fp="$(openssl pkey -pubin -in "$work/db.pub.pem" -outform DER | sha256sum | cut -d' ' -f1)"
[[ "$vault_fp" == "$db_fp" ]] \
  || fail "vault key ($vault_fp) is not the active key's partner ($db_fp)"
log "signing key matches the active row in signing_keys ($db_fp)"

printf 'phone-diary-drill' > "$work/message"
openssl pkeyutl -sign -inkey "$signing_key" -rawin -in "$work/message" -out "$work/message.sig" 2>/dev/null \
  || fail "the vault signing key could not sign"
openssl pkeyutl -verify -pubin -inkey "$work/signing.pub.pem" -rawin \
  -in "$work/message" -sigfile "$work/message.sig" >/dev/null 2>&1 \
  || fail "a signature made with the vault key did not verify"
log "signed and verified a challenge with the vault key"

kek_file="$secrets_root/$DRILL_BREAKGLASS_KEK_FILE"
if [[ -r "$kek_file" ]]; then
  kek="$(tr -d '\r\n' < "$kek_file")"
  [[ ${#kek} -ge 32 ]] || fail "the break-glass KEK in the vault is shorter than 32 characters"
  # The KEK is a passphrase, not a value the script controls: quote it for SQL.
  kek_sql="${kek//\'/\'\'}"
  seeded="$(dpsql -c "select count(*) from public.device_breakglass_keys")"
  if [[ "$seeded" == "0" ]]; then
    log "no break-glass seeds stored yet; KEK read and length-checked only"
  else
    # Session-local, so nothing is written to the database being verified. The
    # column is bytea; base64 it so the value survives the shell round trip.
    seal="$(dpsql -c "select encode(seed_ciphertext, 'base64') from public.device_breakglass_keys limit 1")"
    opened="$(dpsql -c "begin;
      select set_config('app.breakglass_kek', '$kek_sql', true);
      select length(extensions.pgp_sym_decrypt_bytea(decode('$seal', 'base64'), public.pd_breakglass_kek(), 'cipher-algo=aes256'));
      rollback;" 2>/dev/null | tail -1 || true)"
    [[ "$opened" == "32" ]] || fail "a stored break-glass seed did not open with the vault KEK"
    log "opened a stored break-glass seed ($seeded device(s) sealed)"
  fi
else
  log "no $DRILL_BREAKGLASS_KEK_FILE in the vault; break-glass not exercised"
fi

# ---------------------------------------------------------------------------
# 6. portal boot (optional)
# ---------------------------------------------------------------------------
step "portal"
if [[ "$DRILL_PORTAL" != "1" ]]; then
  log "SKIP  DRILL_PORTAL is not 1 — the portal boot is the RTO measurement;"
  log "      set DRILL_PORTAL=1 and either DRILL_SUPABASE_URL=<api over the restored db>"
  log "      or DRILL_START_API=1 (this script starts PostgREST against it)."
else
  if [[ -z "${DRILL_SUPABASE_URL:-}" ]]; then
    [[ "${DRILL_START_API:-0}" == "1" ]] \
      || fail "DRILL_PORTAL=1 requires DRILL_SUPABASE_URL or DRILL_START_API=1"

    # PostgREST is the API the portal already talks to and it is open source, so
    # a drill can stand one up in front of the restored database instead of
    # asking the operator to build a whole stack first. The database port is
    # published for it; the host-gateway alias is how a container reaches the
    # host's loopback.
    api_port="${DRILL_API_PORT:-3099}"
    db_port="${DRILL_DB_PORT:-3098}"
    jwt_secret="$(openssl rand -hex 32)"
    anon_jwt="$(node -e '
      const crypto = require("crypto");
      const enc = (o) => Buffer.from(JSON.stringify(o)).toString("base64url");
      const head = enc({ alg: "HS256", typ: "JWT" });
      const body = enc({ role: "anon", iss: "drill", exp: Math.floor(Date.now() / 1000) + 3600 });
      const sig = crypto.createHmac("sha256", process.argv[1]).update(head + "." + body).digest("base64url");
      console.log(head + "." + body + "." + sig);' "$jwt_secret")"
    docker run --detach --rm --name "$postgrest_name" \
      --add-host=host.docker.internal:host-gateway \
      -p "${api_port}:3000" \
      --env PGRST_DB_URI="postgres://postgres:${db_password}@host.docker.internal:${db_port}/${PGDATABASE}" \
      --env PGRST_DB_SCHEMAS=public \
      --env PGRST_DB_ANON_ROLE=anon \
      --env PGRST_JWT_SECRET="$jwt_secret" \
      "${POSTGREST_IMAGE:-public.ecr.aws/supabase/postgrest:v16.6}" >/dev/null
    DRILL_SUPABASE_URL="http://127.0.0.1:${api_port}"
    DRILL_ANON_KEY="$anon_jwt"
    api_ready=0
    for _ in $(seq 1 30); do
      if curl -fsS "$DRILL_SUPABASE_URL/" >/dev/null 2>&1; then
        api_ready=1
        break
      fi
      sleep 1
    done
    [[ "$api_ready" == "1" ]] || fail "PostgREST never answered on $DRILL_SUPABASE_URL"
    log "PostgREST is serving the restored database on $DRILL_SUPABASE_URL"
  fi

  port="${DRILL_PORTAL_PORT:-8099}"
  log_file="$work/portal.log"
  (
    cd "$(dirname "$0")/../.."
    SUPABASE_URL="$DRILL_SUPABASE_URL" \
    PORTAL_SUPABASE_URL="$DRILL_SUPABASE_URL" \
    SUPABASE_ANON_KEY="${DRILL_ANON_KEY:-}" \
    PORTAL_SUPABASE_ANON_KEY="${DRILL_ANON_KEY:-}" \
    PORT="$port" \
    PORTAL_PUBLIC_URL="http://127.0.0.1:$port" \
    PORTAL_EMAIL_SIGNIN=off \
    exec node portal/src/index.js
  ) >"$log_file" 2>&1 &
  portal_pid=$!

  page=""
  for _ in $(seq 1 60); do
    page="$(curl -fsS -o /dev/null -w '%{http_code}' "http://127.0.0.1:$port/sign-in" 2>/dev/null || true)"
    [[ "$page" == "200" ]] && break
    kill -0 "$portal_pid" >/dev/null 2>&1 || break
    sleep 1
  done
  if [[ "$page" != "200" ]]; then
    tail -20 "$log_file" >&2 || true
    fail "the portal did not serve /sign-in (last status: ${page:-none})"
  fi
  log "portal served /sign-in in $((SECONDS - stage_started))s"
fi

# ---------------------------------------------------------------------------
# verdict
# ---------------------------------------------------------------------------
total_seconds=$((SECONDS - started))
step "verdict"
if [[ "$total_seconds" -gt "$RTO_SECONDS" ]]; then
  fail "drill took ${total_seconds}s, over the ${RTO_SECONDS}s recovery objective"
fi
log "DRILL: PASS — restored, counted, chained, isolated and keyed in ${total_seconds}s (RTO ${RTO_SECONDS}s)"
