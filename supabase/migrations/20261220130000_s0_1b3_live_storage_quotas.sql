-- Round-12 Packet 26 Part B3 / KB-S0-1B1
--
-- Keep archived_device_events outside the storage pressure budget.  It is immutable
-- evidence, not live event storage, and must not make the breaker shed live data or
-- report a pressure band.  Hourly ingest quotas likewise count only rows currently
-- in the live tables; the existing quota functions already use device_events,
-- comms_metadata, and enforcement_decisions rather than the archive.

create or replace function public.pd_live_event_storage_bytes()
returns bigint
language sql
stable
security definer
set search_path = pg_catalog, public, pg_temp
as $$
  select
    coalesce(pg_total_relation_size(to_regclass('public.device_events')), 0)
    + coalesce(pg_total_relation_size(to_regclass('public.event_embeddings')), 0)
    + coalesce(pg_total_relation_size(to_regclass('public.screen_snapshots')), 0);
$$;

revoke all on function public.pd_live_event_storage_bytes() from public, anon, authenticated;

-- Rebuild the latest breaker definition (20261215150000) without changing its
-- thresholds, shedding horizons, return contract, or live-row shedding behavior.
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
  v_shed_snapshots int := 0;
  v_offloaded int := 0;
begin
  v_budget := greatest(v_budget, 50 * 1024 * 1024);
  v_shed_days := greatest(7, least(v_shed_days, 3650));
  v_critical_days := greatest(1, least(v_critical_days, v_shed_days));

  -- A caller-supplied byte count remains available for deterministic boundary
  -- tests. Scheduled runs measure live event storage only; archived rows are not
  -- part of this budget.
  v_bytes := coalesce(p_bytes, public.pd_live_event_storage_bytes());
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
      'shed_embeddings', 0, 'offloaded_live', 0, 'archive_mutated', false,
      'shed_snapshots', 0);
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
      'embedding_shed_days', case when v_band = 'critical' then v_critical_days else v_shed_days end));

  if v_percent >= 85 then
    with expendable as (
      select m.event_row_id
      from public.event_embeddings m
      join public.device_events e on e.id = m.event_row_id
      where e.retention_expires_at < now() - make_interval(days => v_shed_days)
      order by e.retention_expires_at, m.event_row_id
      limit 5000
    ), gone as (
      delete from public.event_embeddings m
       using expendable x
       where m.event_row_id = x.event_row_id
      returning m.event_row_id
    )
    select count(*) into v_shed from gone;
  end if;

  -- High pressure sheds only snapshots older than 24 hours. Critical pressure
  -- sheds any remaining snapshot, but both paths are oldest-first and bounded.
  if v_percent >= 95 then
    with expendable as (
      select s.device_id, s.event_id
      from public.screen_snapshots s
      order by s.received_at, s.device_id, s.event_id
      limit 20000
    ), gone as (
      delete from public.screen_snapshots s
       using expendable x
       where s.device_id = x.device_id
         and s.event_id = x.event_id
      returning s.event_id
    )
    select count(*) into v_shed_snapshots from gone;
  elsif v_percent >= 85 then
    with expendable as (
      select s.device_id, s.event_id
      from public.screen_snapshots s
      where s.received_at < now() - interval '24 hours'
      order by s.received_at, s.device_id, s.event_id
      limit 5000
    ), gone as (
      delete from public.screen_snapshots s
       using expendable x
       where s.device_id = x.device_id
         and s.event_id = x.event_id
      returning s.event_id
    )
    select count(*) into v_shed_snapshots from gone;
  end if;

  if v_percent >= 95 then
    with expendable as (
      select m.event_row_id
      from public.event_embeddings m
      join public.device_events e on e.id = m.event_row_id
      where e.retention_expires_at < now() - make_interval(days => v_critical_days)
      order by e.retention_expires_at, m.event_row_id
      limit 20000
    ), gone as (
      delete from public.event_embeddings m
       using expendable x
       where m.event_row_id = x.event_row_id
      returning m.event_row_id
    )
    select count(*) into v_shed from gone;

    v_offloaded := coalesce((public.job_offload_expired_v1(50000)) ->> 'offloaded', '0')::int;
  end if;

  return jsonb_build_object(
    'bytes', v_bytes,
    'budget_bytes', v_budget,
    'percent', v_percent,
    'band', v_band,
    'shed_embeddings', v_shed,
    'offloaded_live', v_offloaded,
    'archive_mutated', false,
    'shed_snapshots', v_shed_snapshots);
end;
$$;

revoke all on function public.job_storage_circuit_breaker_v1(bigint) from public, anon, authenticated;
grant execute on function public.job_storage_circuit_breaker_v1(bigint) to service_role;

comment on function public.job_storage_circuit_breaker_v1(bigint) is
  'Storage bands measure live device_events, event_embeddings, and screen_snapshots only; archived_device_events is excluded and never updated or deleted here (R12-PG-03).';

comment on function public.ingest_events_for_device(uuid, jsonb) is
  'Hourly quota counts live device_events only; archived_device_events is excluded.';
