#!/usr/bin/env bash
# What the embedding table costs, and whether its index is still worth traversing.
#
# The storage breaker in SQL watches the whole database. This watches the one table that
# is most of it — and it exists as a shell script rather than a scheduled job for one
# reason: `REINDEX INDEX CONCURRENTLY` cannot run inside a transaction block, so it cannot
# be called from a function at all. The measurement is the database's job; the rebuild is
# psql's.
#
# Read-only by default. `--apply` vacuums both embedding tables (which clears dead tuples
# from the HNSW graph) and then rebuilds the two HNSW indexes concurrently. Both statements
# run outside a transaction, so a search is never blocked behind the rebuild.
#
# Usage:
#   DB_CONTAINER=supabase_db_phone-diary tools/ops/reindex-embeddings.sh
#   DATABASE_URL='postgresql://…' tools/ops/reindex-embeddings.sh --apply
#   tools/ops/reindex-embeddings.sh --apply --force   # rebuild regardless of the verdict
#
# Exit status: 0 always when only reporting. With --apply: 0 on success, 2 when the
# database could not be read, 3 when a rebuild was attempted and failed.
set -uo pipefail

APPLY=0
FORCE=0
for argument in "$@"; do
  case "$argument" in
    --apply) APPLY=1 ;;
    --force) FORCE=1 ;;
    -h|--help) sed -n '2,18p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "unknown argument: $argument" >&2; exit 2 ;;
  esac
done

if [ -n "${DB_CONTAINER:-}" ]; then
  run() { docker exec -i "$DB_CONTAINER" psql -U "${PGUSER:-postgres}" -d "${PGDATABASE:-postgres}" "$@"; }
elif [ -n "${DATABASE_URL:-}" ]; then
  run() { psql "$DATABASE_URL" "$@"; }
else
  echo "error: set DATABASE_URL (or DB_CONTAINER for the local stack)" >&2
  exit 2
fi

health=$(run -X -q -tA -v ON_ERROR_STOP=1 <<'SQL'
select jsonb_pretty(public.embedding_storage_health_v1());
SQL
) || { echo "error: could not read storage health" >&2; exit 2; }

echo "$health"
echo

verdict=$(run -X -q -tA -v ON_ERROR_STOP=1 <<'SQL'
select (public.embedding_storage_health_v1() ->> 'reindex_recommended');
SQL
) || { echo "error: could not read the reindex verdict" >&2; exit 2; }

if [ "$verdict" != "true" ] && [ "$FORCE" != "1" ]; then
  echo "index: no rebuild recommended (dead entries are below a fifth, or autovacuum is keeping up)"
  exit 0
fi

echo "index: rebuild recommended — a fifth or more of the graph is dead entries and vacuum is an hour behind"

if [ "$APPLY" != "1" ]; then
  echo "re-run with --apply to vacuum and rebuild both HNSW indexes concurrently"
  exit 0
fi

# VACUUM first: it clears the dead tuples and is cheap. REINDEX after: it is the part that
# fixes a graph whose structure was written and rewritten past the point of being worth
# traversing. Neither is inside a transaction — psql autocommits each statement, which is
# what CONCURRENTLY and VACUUM both require.
status=0
for statement in \
  "vacuum (analyze) public.event_embeddings" \
  "vacuum (analyze) public.archived_device_events" \
  "reindex index concurrently public.event_embeddings_hnsw_idx" \
  "reindex index concurrently public.archived_device_events_hnsw_idx"; do
  echo "== $statement"
  if ! run -X -q -v ON_ERROR_STOP=1 -c "$statement"; then
    echo "failed: $statement" >&2
    status=3
    break
  fi
done

if [ "$status" = "0" ]; then
  echo
  echo "== after"
  run -X -q -tA -v ON_ERROR_STOP=1 <<'SQL'
select jsonb_pretty(public.embedding_storage_health_v1() - 'settings');
SQL
fi
exit "$status"
