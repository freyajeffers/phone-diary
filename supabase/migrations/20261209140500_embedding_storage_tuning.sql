-- §19.4 capacity: the embedding table's storage parameters, and one place to ask
-- whether its index has stopped being worth its size.
--
-- Measured (tools/capacity/run.sh, 100 synthetic devices) `event_embeddings` is 71.5% of
-- a full database — 8.0 KB of every 11.2 KB — and a 2,000-row device costs more there than
-- in every other table put together. Three consequences drive this migration.
--
-- 1. Autovacuum defaults are wrong for it. `autovacuum_vacuum_scale_factor = 0.2` waits
--    for one dead row in five; on a table whose whole purpose is to be rewritten when a
--    model changes and emptied when retention runs, that is bloat held in the budget the
--    sweep was protecting. 5% fires sooner, and an explicit `threshold` keeps a large
--    table from vacuuming on every other delete while a small one still has to reach a
--    floor before a vacuum is worth starting. At 250 the threshold and 5% are equal at
--    5,000 rows: below that the floor dominates (a one-household table vacuuming after
--    ~350 dead rows, under 3 MB of a 500 MB budget), above it the fraction does.
--    `analyze` runs at 2% because the planner's row estimate is what decides whether the
--    HNSW index is used at all, and a stale estimate on an 85%-of-storage table is a
--    query that silently stops using it.
--
-- 2. `fillfactor = 90` on the live table only. Re-embedding is an in-place update of a
--    1.5 KB halfvec; without free space per page every update rewrites the tuple and
--    moves it, which also churns the HNSW entry. Ten percent of the live table buys
--    in-page updates. The archive does *not* get it: its updates are bulk
--    `embedding = null` immediately before the rows are deleted, so reserving space
--    there would be eleven percent more archive for no reuse at all.
--
-- 3. Deleted HNSW entries stay in the graph until VACUUM rebuilds the index, and past
--    roughly a fifth dead the index costs more to traverse than it saves. That is an
--    operator decision, not something a scheduled job should take unilaterally:
--    `REINDEX INDEX CONCURRENTLY` cannot run inside a transaction block, so it cannot be
--    called from a function at all. `embedding_storage_health_v1()` reports the measured
--    ratio and the verdict; `tools/ops/reindex-embeddings.sh` acts on it.

alter table public.event_embeddings
  set (
    fillfactor = 90,
    autovacuum_vacuum_scale_factor = 0.05,
    autovacuum_vacuum_threshold = 250,
    autovacuum_analyze_scale_factor = 0.02
  );

alter table public.archived_device_events
  set (
    autovacuum_vacuum_scale_factor = 0.05,
    autovacuum_vacuum_threshold = 250,
    autovacuum_analyze_scale_factor = 0.02
  );

comment on table public.event_embeddings is
  'One halfvec(768) per retained event — the dominant storage cost (§19.4). fillfactor 90 for in-place re-embeds; autovacuum at 5% / 250 rows because retention empties it twice an hour.';

-- ---------------------------------------------------------------------------
-- Health: rows, bytes, dead ratio, and whether the index needs a rebuild
--
-- The measured values are parameters for the same reason the storage breaker takes a
-- byte count: a rule that cannot be tested at its boundary is a rule nobody knows the
-- shape of. A scheduled or operator call passes no arguments and measures.
-- ---------------------------------------------------------------------------
create or replace function public.embedding_storage_health_v1(
  p_live_bytes bigint default null,
  p_dead_tuples bigint default null,
  p_live_tuples bigint default null,
  p_last_autovacuum timestamptz default null
)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  -- 245 MiB: the §19.4 allocation for diary_embeddings inside a 500 MiB database.
  v_budget bigint := coalesce(
    nullif(current_setting('app.embedding_budget_bytes', true), '')::bigint,
    256901120);
  v_live_bytes bigint;
  v_live_tup bigint;
  v_dead bigint;
  v_vacuum timestamptz;
  v_arch_bytes bigint;
  v_arch_tup bigint;
  v_dead_ratio numeric;
  v_reindex boolean := false;
  v_reason text := 'ok';
begin
  select pg_total_relation_size('public.event_embeddings'::regclass) into v_live_bytes;
  select pg_total_relation_size('public.archived_device_events'::regclass) into v_arch_bytes;
  select coalesce(s.n_live_tup, 0), coalesce(s.n_dead_tup, 0), s.last_autovacuum
    into v_live_tup, v_dead, v_vacuum
    from pg_stat_user_tables s
   where s.relid = 'public.event_embeddings'::regclass;
  select coalesce(s.n_live_tup, 0) into v_arch_tup
    from pg_stat_user_tables s
   where s.relid = 'public.archived_device_events'::regclass;

  v_live_bytes := coalesce(p_live_bytes, v_live_bytes);
  v_dead := coalesce(p_dead_tuples, v_dead, 0);
  v_live_tup := coalesce(p_live_tuples, v_live_tup, 0);
  v_vacuum := coalesce(p_last_autovacuum, v_vacuum);

  v_dead_ratio := case
    when v_dead + v_live_tup > 0 then round(v_dead::numeric / (v_dead + v_live_tup), 4)
    else 0
  end;

  -- Past a fifth dead, and only when vacuum has not already run in the last hour: a
  -- table that autovacuum is keeping up with is not a table to rebuild by hand. The
  -- 1,000-row floor keeps an empty or barely-used table from being reported as "rebuild
  -- this index": a graph over a handful of rows costs nothing to traverse, and a
  -- recommendation that fires on a fresh install is a recommendation operators learn to
  -- ignore.
  if v_dead_ratio >= 0.20 and v_dead >= 1000
     and (v_vacuum is null or v_vacuum < now() - interval '1 hour') then
    v_reindex := true;
    v_reason := 'dead_entries';
  end if;

  return jsonb_build_object(
    'budget_bytes', v_budget,
    'used_bytes', v_live_bytes + v_arch_bytes,
    'percent_of_budget', round(100.0 * (v_live_bytes + v_arch_bytes) / v_budget, 2),
    'over_budget', (v_live_bytes + v_arch_bytes) > v_budget,
    'live', jsonb_build_object(
      'rows', v_live_tup,
      'dead_tuples', v_dead,
      'dead_ratio', v_dead_ratio,
      'total_bytes', v_live_bytes,
      'bytes_per_row', case when v_live_tup > 0 then round(v_live_bytes::numeric / v_live_tup) else null end),
    'archived', jsonb_build_object(
      'rows', v_arch_tup,
      'total_bytes', v_arch_bytes),
    'last_autovacuum', v_vacuum,
    'reindex_recommended', v_reindex,
    'reindex_reason', v_reason,
    'settings', jsonb_build_object(
      'event_embeddings', coalesce((select to_jsonb(c.reloptions)
                                      from pg_class c where c.oid = 'public.event_embeddings'::regclass), '[]'::jsonb),
      'archived_device_events', coalesce((select to_jsonb(c.reloptions)
                                            from pg_class c where c.oid = 'public.archived_device_events'::regclass), '[]'::jsonb)));
end;
$$;

revoke all on function public.embedding_storage_health_v1(bigint, bigint, bigint, timestamptz)
  from public, anon, authenticated;
grant execute on function public.embedding_storage_health_v1(bigint, bigint, bigint, timestamptz)
  to service_role;
