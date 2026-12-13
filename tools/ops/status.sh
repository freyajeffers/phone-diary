#!/usr/bin/env bash
# What an operator needs to see, in one read-only transaction.
#
# The backend now raises its own problems — storage pressure at 75/85/95%, a scheduled job
# three cadences late, a phone that has gone quiet — but an alert nobody can look up is
# only a row. This prints all four answers together, because the first question after
# "storage is at 88%" is "and is retention still running?".
#
# Reads only. The transaction is `begin read only`, so a mistake here cannot change
# anything even by accident.
#
# Two properties this script needs during an incident (R12-SC-08):
#
#   * It answers or it errors; it never hangs. Every statement carries a
#     `statement_timeout` and a `lock_timeout`, and the connection a
#     `PGCONNECT_TIMEOUT` — a status page that waits on a lock is indistinguishable from a
#     database that is down.
#   * Its exit status is derived from a value it asked for, not from the last line it
#     happened to print. The previous version merged stderr into stdout and read the last
#     non-empty line as the critical count, so any warning printed after the query — or a
#     psql notice that looked numeric — became the answer.
#
# Usage:
#   DATABASE_URL='postgresql://…' tools/ops/status.sh
#   DB_CONTAINER=supabase_db_phone-diary tools/ops/status.sh      # local stack
#
# Exit status: 0 when nothing is critical, 3 when an open operator alert is critical, 2
# when the database could not be read or the answer was not in the output. Nothing here
# needs a service-role key: the query runs as the connection's own role, and the ops tables
# are readable by the owner.
set -uo pipefail

TIMEOUT_OPTIONS="-c statement_timeout=15000 -c lock_timeout=5000"
export PGOPTIONS="${PGOPTIONS:-$TIMEOUT_OPTIONS}"
export PGCONNECT_TIMEOUT="${PGCONNECT_TIMEOUT:-10}"

if [ -n "${DB_CONTAINER:-}" ]; then
  psql_run() {
    docker exec -i \
      -e PGOPTIONS -e PGCONNECT_TIMEOUT \
      "$DB_CONTAINER" psql -U "${PGUSER:-postgres}" -d "${PGDATABASE:-postgres}" "$@"
  }
elif [ -n "${DATABASE_URL:-}" ]; then
  psql_run() { psql "$DATABASE_URL" "$@"; }
else
  echo "error: set DATABASE_URL (or DB_CONTAINER for the local stack)" >&2
  exit 2
fi

sql=$(cat <<'SQL'
\set ON_ERROR_STOP on
begin read only;
\echo
\echo '== the 500 MB budget'
select pg_size_pretty(pg_database_size(current_database())) as used,
       pg_size_pretty(coalesce(nullif(current_setting('app.storage_budget_bytes', true), '')::bigint,
                               524288000)) as budget,
       round(100.0 * pg_database_size(current_database())
             / coalesce(nullif(current_setting('app.storage_budget_bytes', true), '')::bigint,
                        524288000), 2) as percent;

\echo
\echo '== open operator alerts'
select kind, severity, dedupe_key, last_seen_at, evidence
from public.ops_alerts
where state <> 'resolved'
order by created_at;

\echo
\echo '== scheduled jobs (three cadences late is an alert)'
select job,
       cadence,
       coalesce(last_success_at, since) as last_success_at_or_since,
       last_failure_at,
       last_error,
       runs,
       failures
from public.job_runs
order by job;

\echo
\echo '== open family alerts'
select a.kind, a.severity, d.nickname, a.created_at, a.evidence
from public.alerts a
left join public.devices d on d.id = a.device_id
where a.state <> 'resolved'
order by a.created_at desc
limit 50;

rollback;
SQL
)

# The one value the exit status is allowed to depend on, asked for on its own so no table
# formatting, notice or warning can be mistaken for it.
marker_sql="select 'critical_open=' || count(*) from public.ops_alerts where state <> 'resolved' and severity = 'critical';"

err=$(mktemp "${TMPDIR:-/tmp}/pd-status-stderr.XXXXXX")
trap 'rm -f -- "$err"' EXIT

if ! output=$(printf '%s\n' "$sql" | psql_run -X -q -t -A -F ' | ' 2>"$err"); then
  echo "error: the database could not be read:" >&2
  sed 's/^/  /' "$err" >&2
  exit 2
fi
if [ -s "$err" ]; then
  # Shown, never parsed: stderr is diagnosis, stdout is the answer.
  echo "note: psql reported on stderr:" >&2
  sed 's/^/  /' "$err" >&2
fi
printf '%s\n' "$output"

if ! marker=$(printf '%s\n' "$marker_sql" | psql_run -X -q -t -A 2>"$err"); then
  echo "error: could not read the critical-alert count:" >&2
  sed 's/^/  /' "$err" >&2
  exit 2
fi
critical=$(printf '%s\n' "$marker" | sed -n 's/^critical_open=\([0-9]\{1,\}\)$/\1/p' | tail -1)
if [ -z "${critical:-}" ]; then
  echo "error: the answer was not in the output (no critical_open marker); refusing to guess" >&2
  printf '%s\n' "$marker" | sed 's/^/  /' >&2
  exit 2
fi
echo "critical_open=$critical"
if [ "$critical" != "0" ]; then
  exit 3
fi
exit 0
