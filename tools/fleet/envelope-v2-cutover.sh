#!/usr/bin/env bash
# Wave S0-2B: run the fleet cutover gate, and record the cutover only if it passes.
#
#   tools/fleet/envelope-v2-cutover.sh                  # report only; writes nothing
#   tools/fleet/envelope-v2-cutover.sh --record <who>    # gate, then record the cutover
#
# Why this exists: retiring `envelope_version = 1` is only safe once every *active*
# phone can verify v2. A phone that cannot refuses v2 bytes and keeps its previous
# limits — a silent outage for a child — so the check is data, not a judgement call,
# and it lives in SQL (`fleet_envelope_v2_readiness`) where the fleet actually is.
# This script is the operator's handle on that gate: it prints who is in the way, and
# it refuses to record a cutover the fleet has not earned.
#
# Exit 0: the fleet is ready (and, with --record, the cutover is recorded — a repeat
#         call returns the first record rather than writing a second one).
# Exit 1: the fleet is not ready. Nothing was written.
# Exit 2: the gate could not run at all (bad arguments, no psql, no database).
#
# Connection: `PD_DATABASE_URL` (a libpq connection string) when set, otherwise the
# local development container `supabase_db_phone-diary` (override with
# `PD_LOCAL_DB_CONTAINER`, and its login with `PD_LOCAL_DB_USER` when the database is
# a plain Postgres rather than a Supabase stack). The URL is never printed: it
# carries a password.
#
# The counting, the readiness predicate and the append-only record all live in
# `supabase/migrations/20261213180000_s0_2b_envelope_v2_cutover.sql`; this script
# only asks and reports, so a hand-run psql session and the release pipeline cannot
# disagree about what "ready" means.
set -uo pipefail

RECORD=0
ACTOR=""

usage() {
  printf 'usage: %s [--record <actor>] [--help]\n' "${0##*/}" >&2
  printf '\n' >&2
  printf '  (no flags)         report the fleet readiness; write nothing\n' >&2
  printf '  --record <actor>   record the cutover, but only when the fleet is ready\n' >&2
}

while (( $# > 0 )); do
  case "$1" in
    --record)
      RECORD=1
      shift
      if (( $# == 0 )) || [[ -z "${1// }" ]]; then
        printf 'refusing: --record needs an actor (for example operator:your-name)\n' >&2
        exit 2
      fi
      ACTOR=$1
      shift
      ;;
    --help|-h)
      usage
      exit 0
      ;;
    *)
      printf 'refusing: unknown argument %s\n' "$1" >&2
      usage
      exit 2
      ;;
  esac
done

if ! command -v python3 >/dev/null 2>&1; then
  printf 'refusing: python3 is required to read the gate'"'"'s answer\n' >&2
  exit 2
fi

PSQL_BIN=${PD_PSQL_BIN:-psql}
if [[ -n "${PD_DATABASE_URL:-}" ]]; then
  # A libpq connection string on the command line, never echoed.
  CONNECT=("$PSQL_BIN" "$PD_DATABASE_URL")
else
  DOCKER_BIN=${PD_DOCKER:-docker}
  if ! command -v "$DOCKER_BIN" >/dev/null 2>&1; then
    printf 'refusing: no PD_DATABASE_URL and no docker to reach %s\n' \
      "${PD_LOCAL_DB_CONTAINER:-supabase_db_phone-diary}" >&2
    exit 2
  fi
  CONNECT=("$DOCKER_BIN" exec -i "${PD_LOCAL_DB_CONTAINER:-supabase_db_phone-diary}"
           "$PSQL_BIN" -U "${PD_LOCAL_DB_USER:-supabase_admin}" -d postgres)
fi

# Every call is unaligned, tuples-only, and stops on error: the gate's answer is one
# JSON line, and a psql error must be a failure of the tool rather than an empty string
# that some later test reads as "no blocked phones".
sql() {
  "${CONNECT[@]}" -X -v ON_ERROR_STOP=1 -tA "$@"
}

readiness=$(sql -c 'select public.fleet_envelope_v2_readiness();') || {
  printf 'refusing: the readiness query did not run (is PD_DATABASE_URL right?)\n' >&2
  exit 2
}

summary=$(printf '%s' "$readiness" | python3 -c '
import json, sys

raw = sys.stdin.read().strip()
try:
    fleet = json.loads(raw)
except ValueError:
    sys.stderr.write("refusing: the database did not answer with JSON (got %r)\n" % raw[:120])
    raise SystemExit(3)

WHY = {
    "missing": "never reported envelope_v2 (a build older than Wave S0-4A)",
    "denied": "reported envelope_v2 as denied",
    "limited": "reported envelope_v2 as limited",
    "unavailable": "reported envelope_v2 as unavailable",
    "not_requested": "reported envelope_v2 as not requested",
    "policy_restricted": "reported envelope_v2 as policy restricted",
}

active = int(fleet.get("active_devices", 0))
capable = int(fleet.get("capable_devices", 0))
blocked = fleet.get("blocked_devices") or []

print("fleet: %d active device%s, %d can verify envelope v2"
      % (active, "" if active == 1 else "s", capable))
for entry in blocked:
    device = str(entry.get("device_id", "?"))
    state = str(entry.get("state", "missing"))
    print("  blocked  %s  %s" % (device, WHY.get(state, state)))

if fleet.get("ready") is True:
    print("cutover: READY — every active phone advertises envelope_v2")
else:
    print("cutover: NOT READY — %d active phone%s cannot verify what would be sent"
          % (len(blocked), "" if len(blocked) == 1 else "s"))
    raise SystemExit(1)
')
summary_rc=$?
if (( summary_rc == 1 )); then
  # "Not ready" is a real answer: print it and stop. Recording is refused here, not
  # attempted and unwound later — a cutover is a fact, not an intent.
  printf '%s\n' "$summary"
  if (( RECORD == 1 )); then
    printf 'nothing was recorded: a cutover is a fact, not an intent\n' >&2
  fi
  exit 1
fi
if (( summary_rc != 0 )); then
  # Anything else is the answer being unusable; the reader already said why on stderr.
  exit 2
fi
printf '%s\n' "$summary"

if (( RECORD == 0 )); then
  printf 'nothing written. Re-run with --record <actor> to record the cutover.\n'
  exit 0
fi

recorded=$(sql -v actor="$ACTOR" <<'SCRIPT'
select public.rpc_record_envelope_v2_cutover_v1(:'actor');
SCRIPT
) || {
  printf 'refusing: the database did not accept the cutover record\n' >&2
  exit 2
}

printf '%s' "$recorded" | python3 -c '
import json, sys

raw = sys.stdin.read().strip()
try:
    row = json.loads(raw)
except ValueError:
    sys.stderr.write("refusing: the record came back unreadable (%r)\n" % raw[:120])
    raise SystemExit(3)

print("recorded: %s by %s at %s (%s of %s active devices could verify v2)"
      % (
          row.get("cutover", "?"),
          row.get("recorded_by", "?"),
          row.get("recorded_at", "?"),
          row.get("capable_devices", "?"),
          row.get("active_devices", "?"),
      ))
' || exit 2
