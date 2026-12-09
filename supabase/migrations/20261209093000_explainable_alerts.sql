-- explainable alerts — a flag that can be followed back to the rows that raised it.
--
-- The alerts table (20261207122000) already carries one kind: a phone that stopped
-- checking in. This migration adds the two facts a parent most needs to be told, and it
-- adds the thing that makes an alert different from a score: `evidence_refs`, a list of
-- the rows the flag was computed from. No opaque number, no "risk: 73".
--
--   GUARD_DISABLED_BURST  three or more `GUARD_DISABLED` events in 24 hours. Not one
--                         switch-off (children do that once and a parent may have agreed
--                         to it) and not a score: the events themselves, with their times.
--   USAGE_SPIKE           a completed day at more than twice the mean of up to seven
--                         earlier days that reported, with a floor of thirty minutes so
--                         that 1 minute becoming 3 is not a headline.
--
-- Lifecycle, and why the two families differ:
--
--   DEVICE_SILENT is a *state*. It resolves when the state ends (the phone speaks again),
--   because "quiet for four hours" stops being true.
--   The two kinds here are *facts about a day*. They resolve when the day they describe
--   is a week old, not when the next run happens to look elsewhere — otherwise a parent
--   who checked the portal on Tuesday would never learn what happened on Monday.
--
-- Deduplication is by `dedupe_key` on the existing partial unique index, so a job that
-- runs every hour refreshes the same row's evidence instead of stacking 24 of them.
--
-- Both kinds are written only by the definer; a client cannot invent an alert, and the
-- acknowledgement RPC (rpc_ack_alert_v1) is unchanged.

-- ---------------------------------------------------------------------------
-- The columns this needs
-- ---------------------------------------------------------------------------
alter table public.alerts drop constraint if exists alerts_kind_check;
alter table public.alerts
  add constraint alerts_kind_check
  check (kind in ('DEVICE_SILENT', 'GUARD_DISABLED_BURST', 'USAGE_SPIKE'));

alter table public.alerts
  add column if not exists evidence_refs jsonb not null default '[]'::jsonb;

alter table public.alerts drop constraint if exists alerts_evidence_refs_shape;
alter table public.alerts
  add constraint alerts_evidence_refs_shape
  check (jsonb_typeof(evidence_refs) = 'array' and jsonb_array_length(evidence_refs) <= 20);

-- An explainable alert with nothing to point at is an opinion. The constraint is the
-- last line of defence: the job below cannot write one even by mistake.
alter table public.alerts drop constraint if exists alerts_explainable_has_refs;
alter table public.alerts
  add constraint alerts_explainable_has_refs
  check (kind in ('DEVICE_SILENT') or jsonb_array_length(evidence_refs) >= 1);

comment on column public.alerts.evidence_refs is
  'The rows the alert was computed from: [{type, id, ...}] — the drill-down, never a score.';

-- ---------------------------------------------------------------------------
-- The detector
-- ---------------------------------------------------------------------------
create or replace function public.job_explainable_alerts_v1()
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_burst_threshold int := coalesce(nullif(current_setting('app.guard_burst_threshold', true), '')::int, 3);
  v_spike_ratio numeric := coalesce(nullif(current_setting('app.usage_spike_ratio', true), '')::numeric, 2.0);
  v_spike_floor int := coalesce(nullif(current_setting('app.usage_spike_floor_seconds', true), '')::int, 1800);
  v_fact_days int := coalesce(nullif(current_setting('app.alert_fact_days', true), '')::int, 7);
  r record;
  v_alert uuid;
  v_refs jsonb;
  v_count int := 0;
  v_bursts int := 0;
  v_spikes int := 0;
  v_resolved int := 0;
  v_aged int := 0;
begin
  v_burst_threshold := greatest(2, least(v_burst_threshold, 20));
  v_spike_ratio := greatest(1.5, least(v_spike_ratio, 20));
  v_spike_floor := greatest(60, least(v_spike_floor, 86400));
  v_fact_days := greatest(1, least(v_fact_days, 30));

  -- -------------------------------------------------------------------------
  -- A burst of guard switch-offs
  -- -------------------------------------------------------------------------
  for r in
    select d.id as device_id,
           d.family_id,
           count(e.id)::int as events,
           min(e.observed_at) as first_at,
           max(e.observed_at) as last_at,
           max((e.observed_at at time zone coalesce(nullif(d.timezone, ''), 'UTC'))::date) as local_date
    from public.devices d
    join public.device_events e
      on e.device_id = d.id
     and e.event_type = 'GUARD_DISABLED'
     and e.observed_at > now() - interval '24 hours'
    where d.enrollment_state = 'active'
    group by d.id, d.family_id
    having count(e.id) >= v_burst_threshold
    order by d.id
  loop
    v_bursts := v_bursts + 1;

    select coalesce(jsonb_agg(ref order by ref ->> 'observed_at' desc), '[]'::jsonb)
      into v_refs
    from (
      select jsonb_build_object(
               'type', 'device_event',
               'id', e.id,
               'event_id', e.event_id,
               'observed_at', e.observed_at) as ref
      from public.device_events e
      where e.device_id = r.device_id
        and e.event_type = 'GUARD_DISABLED'
        and e.observed_at > now() - interval '24 hours'
      order by e.observed_at desc
      limit 20
    ) refs;

    select a.id into v_alert
    from public.alerts a
    where a.family_id = r.family_id
      and a.dedupe_key = 'GUARD_DISABLED_BURST:' || r.device_id
      and a.state <> 'resolved'
    limit 1;

    if v_alert is null then
      insert into public.alerts (
        family_id, device_id, kind, severity, dedupe_key, evidence, evidence_refs)
      values (
        r.family_id, r.device_id, 'GUARD_DISABLED_BURST', 'warning',
        'GUARD_DISABLED_BURST:' || r.device_id,
        jsonb_build_object(
          'event_count', r.events,
          'threshold', v_burst_threshold,
          'window_hours', 24,
          'first_at', r.first_at,
          'last_at', r.last_at,
          'local_date', r.local_date),
        v_refs);
    else
      update public.alerts
         set evidence = jsonb_build_object(
               'event_count', r.events,
               'threshold', v_burst_threshold,
               'window_hours', 24,
               'first_at', r.first_at,
               'last_at', r.last_at,
               'local_date', r.local_date),
             evidence_refs = v_refs
       where id = v_alert;
    end if;

    v_count := v_count + 1;
  end loop;

  -- -------------------------------------------------------------------------
  -- A completed day far above the run of days before it
  --
  -- Stored summaries only: an alert whose evidence is a row that does not exist would be
  -- a sentence a parent cannot drill into. The rollup runs in the same job, before this.
  -- -------------------------------------------------------------------------
  for r in
    with marked as (
      select s.id,
             s.device_id,
             s.family_id,
             s.local_date,
             s.total_foreground_seconds as seconds,
             (now() at time zone coalesce(nullif(d.timezone, ''), 'UTC'))::date as today
      from public.daily_summaries s
      join public.devices d on d.id = s.device_id
      where d.enrollment_state = 'active'
        and s.aggregation_version = 1
    ), latest as (
      select distinct on (device_id) device_id, family_id, local_date, today
      from marked
      where local_date < today
      order by device_id, local_date desc
    )
    select l.device_id,
           l.family_id,
           l.local_date,
           day.seconds,
           day.id as summary_id,
           base.baseline_seconds,
           base.days_compared,
           base.refs
    from latest l
    join marked day
      on day.device_id = l.device_id and day.local_date = l.local_date
    join lateral (
      -- Up to seven earlier days that reported anything, and a baseline that is at least
      -- five minutes: a ratio against a day of eleven seconds says nothing.
      select avg(b.seconds)::int as baseline_seconds,
             count(*)::int as days_compared,
             jsonb_agg(jsonb_build_object(
               'type', 'daily_summary',
               'id', b.id,
               'local_date', b.local_date) order by b.local_date) as refs
      from (
        select m.id, m.local_date, m.seconds
        from marked m
        where m.device_id = l.device_id
          and m.local_date < l.local_date
          and m.seconds > 0
        order by m.local_date desc
        limit 7
      ) b
      having count(*) >= 2 and avg(b.seconds) >= 300
    ) base on true
    where day.seconds >= v_spike_floor
      and day.seconds > v_spike_ratio * base.baseline_seconds
    order by l.device_id
  loop
    v_spikes := v_spikes + 1;

    v_refs := (r.refs) || jsonb_build_array(
      jsonb_build_object(
        'type', 'daily_summary',
        'id', r.summary_id,
        'local_date', r.local_date));

    select a.id into v_alert
    from public.alerts a
    where a.family_id = r.family_id
      and a.dedupe_key = 'USAGE_SPIKE:' || r.device_id || ':' || r.local_date
      and a.state <> 'resolved'
    limit 1;

    if v_alert is null then
      insert into public.alerts (
        family_id, device_id, kind, severity, dedupe_key, evidence, evidence_refs)
      values (
        r.family_id, r.device_id, 'USAGE_SPIKE', 'warning',
        'USAGE_SPIKE:' || r.device_id || ':' || r.local_date,
        jsonb_build_object(
          'local_date', r.local_date,
          'day_seconds', r.seconds,
          'baseline_seconds', r.baseline_seconds,
          'days_compared', r.days_compared,
          'multiple', round(r.seconds::numeric / greatest(r.baseline_seconds, 1), 2)),
        v_refs);
    else
      update public.alerts
         set evidence = jsonb_build_object(
               'local_date', r.local_date,
               'day_seconds', r.seconds,
               'baseline_seconds', r.baseline_seconds,
               'days_compared', r.days_compared,
               'multiple', round(r.seconds::numeric / greatest(r.baseline_seconds, 1), 2)),
             evidence_refs = v_refs
       where id = v_alert;
    end if;

    v_count := v_count + 1;
  end loop;

  -- -------------------------------------------------------------------------
  -- Facts age out; states resolve
  --
  -- A burst whose last event is older than the fact window has been visible for that
  -- long. A spike whose day is that old likewise. Neither resolves because a later run
  -- looked at a different day — a parent who was away must still find it.
  -- -------------------------------------------------------------------------
  update public.alerts a
     set state = 'resolved', resolved_at = now()
   where a.kind = 'GUARD_DISABLED_BURST'
     and a.state <> 'resolved'
     and coalesce((a.evidence ->> 'last_at')::timestamptz, a.created_at)
           < now() - make_interval(days => v_fact_days);
  get diagnostics v_resolved = row_count;

  update public.alerts a
     set state = 'resolved', resolved_at = now()
   where a.kind = 'USAGE_SPIKE'
     and a.state <> 'resolved'
     and coalesce((a.evidence ->> 'local_date')::date, a.created_at::date)
           < (now() at time zone 'UTC')::date - v_fact_days;
  get diagnostics v_aged = row_count;
  v_resolved := v_resolved + v_aged;

  return jsonb_build_object(
    'bursts', v_bursts,
    'spikes', v_spikes,
    'raised_or_refreshed', v_count,
    'aged_out', v_resolved);
end;
$$;

revoke all on function public.job_explainable_alerts_v1() from public, anon, authenticated;
grant execute on function public.job_explainable_alerts_v1() to service_role;

-- ---------------------------------------------------------------------------
-- Priority-2 shedding
--
-- Above 80% of the storage budget the context snapshots are the first thing to go: they
-- are the least valuable, most replaceable rows in the database, and a phone will send
-- another one on its next check-in. Nothing a parent would call history is touched here.
-- ---------------------------------------------------------------------------
create or replace function public.job_shed_context_snapshots_v1()
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_budget bigint := coalesce(nullif(current_setting('app.storage_budget_bytes', true), '')::bigint, 524288000);
  v_shed_ratio numeric := coalesce(nullif(current_setting('app.context_shed_ratio', true), '')::numeric, 0.80);
  v_ratio numeric;
  v_removed int := 0;
begin
  v_budget := greatest(v_budget, 1);
  v_ratio := pg_database_size(current_database())::numeric / v_budget::numeric;

  if v_ratio < v_shed_ratio then
    return jsonb_build_object('shed', 0, 'used_ratio', round(v_ratio, 3));
  end if;

  -- Keep two days and the TTL's own clock; everything older is expendable context.
  delete from public.context_snapshots
   where expires_at <= now() + interval '5 days';
  get diagnostics v_removed = row_count;

  return jsonb_build_object('shed', v_removed, 'used_ratio', round(v_ratio, 3));
end;
$$;

revoke all on function public.job_shed_context_snapshots_v1() from public, anon, authenticated;
grant execute on function public.job_shed_context_snapshots_v1() to service_role;
