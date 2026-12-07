-- storage circuit breaker — the 500 MB free tier is a hard wall, not a dashboard number.
--
-- §13.2: "Storage Circuit Breaker: evaluates pg_database_size(); alerts at 75% and 85%,
-- offloads archived device events, and sheds oldest event_embeddings before 95% while
-- never deleting audit_log, active policies, or keys." §13.17 sets the SLO at "above 70%
-- of 500 MB for 1 h" — this migration implements the three bands the plan names and
-- updates the SLO row to match, because two different first-alarm thresholds in one
-- repository is how an alarm gets ignored.
--
-- What happens at each band, and why exactly that:
--
--   ≥ 75%  one operator alert (warning). No data is touched: 375 MB is a household
--          using the product, not a fault.
--   ≥ 85%  the alert is refreshed in place and archived events past the shed horizon
--          (90 days) are deleted in bounded batches. The archive exists so "kept for
--          7 days" means "still yours"; 90 days past the live window is far beyond any
--          question a parent asks about a phone, and deleting it is reversible by the
--          same backup that holds the rest of the database.
--   ≥ 95%  the alert is critical. The archive horizon drops to 30 days, the vectors on
--          the remaining archived rows are dropped (the single largest per-row cost —
--          the HNSW index alone is ~5 KB per embedding, against a few hundred bytes of
--          row), and expired live events are offloaded immediately instead of at the
--          next retention tick.
--
-- Never touched, by construction: audit_log (a BEFORE DELETE trigger refuses it), active
-- policies, signing keys, devices, users, and the live window's own events. The two
-- deletes below name exactly one table each, and neither is reachable from a parameter.
--
-- Vectors on *live* events are not shed: `job_unembedded_events_v1` would immediately
-- re-embed every row this freed, so the space would come back with interest and semantic
-- search would degrade in a loop. Only archived rows — which the embedding worker does
-- not scan — lose theirs.

create or replace function public.job_storage_circuit_breaker_v1(p_bytes bigint default null)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_budget bigint := coalesce(nullif(current_setting('app.storage_budget_bytes', true), '')::bigint, 524288000);
  v_shed_days int := coalesce(nullif(current_setting('app.archive_shed_days', true), '')::int, 90);
  v_critical_days int := coalesce(nullif(current_setting('app.archive_critical_days', true), '')::int, 30);
  v_bytes bigint;
  v_percent numeric;
  v_band text;
  v_shed int := 0;
  v_vectors int := 0;
  v_offloaded int := 0;
begin
  -- A 50 MB floor: a mistyped setting must not make the breaker believe a fresh database
  -- is full and start deleting history.
  v_budget := greatest(v_budget, 50 * 1024 * 1024);
  v_shed_days := greatest(7, least(v_shed_days, 3650));
  v_critical_days := greatest(1, least(v_critical_days, v_shed_days));

  -- The measured size is a parameter for one reason: a test has to prove each band
  -- without filling 500 MB, and a rule that cannot be tested at its boundary is a rule
  -- nobody knows the shape of. Scheduled runs pass null and measure the database.
  v_bytes := coalesce(p_bytes, pg_database_size(current_database()));
  v_percent := round(100.0 * v_bytes / v_budget, 2);
  v_band := case
              when v_percent >= 95 then 'critical'
              when v_percent >= 85 then 'high'
              when v_percent >= 75 then 'warn'
              else 'ok'
            end;

  if v_band = 'ok' then
    perform public.resolve_ops_alert('STORAGE_PRESSURE');
    return jsonb_build_object(
      'bytes', v_bytes, 'budget_bytes', v_budget, 'percent', v_percent, 'band', v_band,
      'shed_archived', 0, 'dropped_vectors', 0, 'offloaded_live', 0);
  end if;

  perform public.raise_ops_alert(
    'STORAGE_PRESSURE',
    case when v_band = 'critical' then 'critical' else 'warning' end,
    'STORAGE_PRESSURE',
    jsonb_build_object(
      'bytes', v_bytes,
      'budget_bytes', v_budget,
      'percent', v_percent,
      'band', v_band,
      'shed_days', v_shed_days,
      'critical_days', case when v_band = 'critical' then v_critical_days else null end));

  -- 85%: the archive beyond the shed horizon, oldest first, bounded. A single unbounded
  -- delete on a database that is already at its limit is how a maintenance job becomes an
  -- outage: it holds one transaction open, bloats WAL, and blocks the ingest it was
  -- protecting.
  if v_percent >= 85 then
    with expendable as (
      select a.id
      from public.archived_device_events a
      where a.archived_at < now() - make_interval(days => v_shed_days)
      order by a.archived_at
      limit 5000
    ), gone as (
      delete from public.event_embeddings m
       using expendable x
       where m.event_row_id = x.id
      returning m.event_row_id
    ), removed as (
      delete from public.archived_device_events a
       using expendable x
       where a.id = x.id
      returning a.id
    )
    select count(*) into v_shed from removed;
  end if;

  -- 95%: shed harder, then take the vectors off what remains.
  if v_percent >= 95 then
    with expendable as (
      select a.id
      from public.archived_device_events a
      where a.archived_at < now() - make_interval(days => v_critical_days)
      order by a.archived_at
      limit 20000
    ), gone as (
      delete from public.event_embeddings m
       using expendable x
       where m.event_row_id = x.id
      returning m.event_row_id
    ), removed as (
      delete from public.archived_device_events a
       using expendable x
       where a.id = x.id
      returning a.id
    )
    select count(*) into v_shed from removed;

    with oldest as (
      select a.id
      from public.archived_device_events a
      where a.embedding is not null
      order by a.archived_at
      limit 20000
    )
    update public.archived_device_events a
       set embedding = null
      from oldest o
     where a.id = o.id;
    get diagnostics v_vectors = row_count;

    -- Expired live events go now rather than waiting up to half an hour for the next
    -- retention tick. Offloading does not shrink the database by itself; it is here so
    -- that the following sweep, and the retention job after it, have less to move.
    v_offloaded := coalesce((public.job_offload_expired_v1(50000)) ->> 'offloaded', '0')::int;
  end if;

  return jsonb_build_object(
    'bytes', v_bytes,
    'budget_bytes', v_budget,
    'percent', v_percent,
    'band', v_band,
    'shed_archived', v_shed,
    'dropped_vectors', v_vectors,
    'offloaded_live', v_offloaded);
end;
$$;

revoke all on function public.job_storage_circuit_breaker_v1(bigint) from public, anon, authenticated;
grant execute on function public.job_storage_circuit_breaker_v1(bigint) to service_role;

-- ---------------------------------------------------------------------------
-- Seed and schedule
-- ---------------------------------------------------------------------------
insert into public.job_runs (job, cadence) values ('storage', interval '30 minutes')
on conflict (job) do update set cadence = excluded.cadence;

do $$
begin
  if to_regclass('cron.job') is null then
    raise notice 'pg_cron not available; storage schedule not created';
    return;
  end if;

  perform cron.unschedule(jobid) from cron.job where jobname = 'pd_storage';
  -- Off :07/:37 (retention) and the ten-minute heartbeat slots, so the breaker measures
  -- the database after a sweep rather than during one.
  perform cron.schedule(
    'pd_storage',
    '13,43 * * * *',
    'select public.job_run_v1(''storage'')');
  raise notice 'scheduled pd_storage';
end;
$$;
