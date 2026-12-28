#!/usr/bin/env bash
# Static PL/pgSQL verification gate using `plpgsql_check`.
#
# Runs `plpgsql_check_function_tb()` against every non-trigger PL/pgSQL function in
# `public` inside a rolled-back transaction (leaving no schema changes behind).
# Fails on any `error`-level finding; warnings are printed for operator visibility.
# Skips cleanly with exit 0 if `plpgsql_check` is not available on the target Postgres.
#
# Usage:
#   tools/check-plpgsql.sh                       # uses local supabase_db_phone-diary container
#   DATABASE_URL=postgres://... tools/check-plpgsql.sh
set -euo pipefail

run_psql() {
  if [[ -n "${DATABASE_URL:-}" ]]; then
    psql "$DATABASE_URL" -v ON_ERROR_STOP=1 -At "$@"
  else
    docker exec -i supabase_db_phone-diary psql -U postgres -d postgres -v ON_ERROR_STOP=1 -At "$@"
  fi
}

if ! avail=$(run_psql -c "select count(*) from pg_available_extensions where name = 'plpgsql_check';"); then
  echo "  FAIL  unable to query Postgres for plpgsql_check availability" >&2
  exit 1
fi
if [[ "$avail" != "1" ]]; then
  echo "  SKIP  plpgsql_check extension not available on target Postgres"
  exit 0
fi

output=$(run_psql <<'SQL'
begin;
create extension if not exists plpgsql_check with schema extensions;

select
  format(
    '%s|%s|%s:%s|%s',
    coalesce(chk.level, 'info'),
    p.oid::regprocedure,
    coalesce(chk.lineno::text, '0'),
    coalesce(chk.sqlstate, ''),
    replace(coalesce(chk.message, ''), E'\n', ' ')
  )
from pg_proc p
join pg_namespace n on n.oid = p.pronamespace
join pg_language l on l.oid = p.prolang
cross join lateral extensions.plpgsql_check_function_tb(p.oid) as chk
where n.nspname = 'public'
  and l.lanname = 'plpgsql'
  and p.prorettype <> 'trigger'::regtype
order by
  case chk.level when 'error' then 0 when 'warning' then 1 else 2 end,
  p.proname,
  chk.lineno;

rollback;
SQL
)

errors=0
warnings=0
while IFS= read -r line; do
  [[ -z "$line" ]] && continue
  case "$line" in
    error\|*)
      echo "  ERROR $line" >&2
      errors=$((errors + 1))
      ;;
    warning\|*)
      echo "  WARN  $line"
      warnings=$((warnings + 1))
      ;;
  esac
done <<<"$output"

if (( errors > 0 )); then
  echo "  FAIL  plpgsql_check found $errors error(s) ($warnings warning(s))" >&2
  exit 1
fi

echo "  PASS  plpgsql_check (0 errors, $warnings warning(s))"
