-- daily summaries — a year of history the free tier can afford.
--
-- The diary keeps 72 hours of events and 90 days of usage buckets. A parent who wants to
-- know what last March looked like has nothing to read: `daily_summaries` has been in the
-- data documents since the beginning and no migration ever created it (recorded in
-- docs/10-decisions.md §19.4, which also removed it from the storage model because the
-- capacity harness was loading a table the product did not have). This migration creates
-- the table the documents describe and the rollup that fills it.
--
-- Shape of the row, and why:
--
--   * One row per device per local date per aggregation version. `local_date` is the
--     phone's own calendar day, because "yesterday" on the phone is not always yesterday
--     on the server.
--   * `top_apps` holds at most three packages with seconds only — no labels, no
--     categories. The budget is < 500 bytes per device per day (§14.3), measured with
--     pg_column_size in supabase/tests/61_daily_summaries.sql against realistic package
--     names; a label is a second copy of a string `device_apps` already holds, and
--     copying it here would blow the budget for a fact nobody reads from this table.
--   * `completeness` is `complete`, `partial` or `degraded`, and it is a claim about the
--     evidence rather than a quality score:
--       complete  every usage bucket for the day was itself complete
--       partial   some bucket was partial or estimated
--       degraded  no buckets arrived at all — the day is unknown, not zero
--     A degraded day must never render as "0 minutes": the portal's badge vocabulary is
--     built on this distinction, and a zero would be a claim the phone did not make.
--   * `aggregation_version` makes a recomputation visible as a new row rather than a
--     quiet overwrite of what a parent was shown last week.
--
-- The rollup is one definition (`daily_summary_compute`) used by both the hourly job and
-- the read RPC, so today's provisional number and yesterday's stored number cannot be
-- computed two different ways.

-- ---------------------------------------------------------------------------
-- The record
-- ---------------------------------------------------------------------------
create table if not exists public.daily_summaries (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  local_date date not null,
  timezone text not null,
  total_foreground_seconds integer not null check (total_foreground_seconds >= 0),
  top_apps jsonb not null default '[]'::jsonb,
  completeness text not null check (completeness in ('complete', 'partial', 'degraded')),
  aggregation_version integer not null default 1 check (aggregation_version between 1 and 100),
  bucket_rows integer not null default 0 check (bucket_rows >= 0),
  computed_at timestamptz not null default now(),
  constraint daily_summaries_key unique (device_id, local_date, aggregation_version),
  constraint daily_summaries_top_apps_shape
    check (jsonb_typeof(top_apps) = 'array' and jsonb_array_length(top_apps) <= 3)
);

comment on table public.daily_summaries is
  'One row per device per local date: the day as the phone reported it, with the completeness of the evidence. Never a score.';

create index if not exists daily_summaries_family_date_idx
  on public.daily_summaries (family_id, local_date desc);
create index if not exists daily_summaries_device_date_idx
  on public.daily_summaries (device_id, local_date desc);

alter table public.daily_summaries enable row level security;

drop policy if exists daily_summaries_read on public.daily_summaries;
create policy daily_summaries_read on public.daily_summaries
  for select to authenticated
  using (public.is_family_member(family_id));

-- Readable, never writable: the rollup is the only writer and it runs as the definer, so
-- a client cannot edit the day it is being shown.
revoke all on public.daily_summaries from anon, authenticated;
grant select on public.daily_summaries to authenticated;

-- ---------------------------------------------------------------------------
-- One day, computed once
--
-- A scalar aggregate: the day exists even when it is empty, and "empty" is a fact
-- ('degraded') rather than an absence — which is what lets the portal say "no report"
-- instead of rendering a zero.
-- ---------------------------------------------------------------------------
create or replace function public.daily_summary_compute(p_device uuid, p_date date)
returns jsonb
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select jsonb_build_object(
    'total_foreground_seconds', coalesce(sum(b.foreground_seconds), 0),
    'bucket_rows', count(b.id)::int,
    'top_apps', coalesce((
      select jsonb_agg(jsonb_build_object('package', t.package_name, 'seconds', t.seconds)
                       order by t.seconds desc, t.package_name)
      from (
        select b2.package_name, sum(b2.foreground_seconds)::int as seconds
        from public.usage_buckets b2
        where b2.device_id = p_device
          and b2.local_date = p_date
        group by b2.package_name
        having sum(b2.foreground_seconds) > 0
        order by sum(b2.foreground_seconds) desc, b2.package_name
        limit 3
      ) t
    ), '[]'::jsonb),
    'completeness', case
      when count(b.id) = 0 then 'degraded'
      when bool_and(b.completeness = 'complete') then 'complete'
      else 'partial'
    end
  )
  from public.usage_buckets b
  where b.device_id = p_device
    and b.local_date = p_date;
$$;

revoke all on function public.daily_summary_compute(uuid, date) from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- The rollup
--
-- Bounded twice: a page of days (31) and only days inside the phone's own lifetime. A
-- date before the phone existed is not a day it missed, and writing a 'degraded' row for
-- it would put a "no report" badge on a fortnight when there was no phone.
-- ---------------------------------------------------------------------------
create or replace function public.job_rollup_daily_summaries_v1(p_days int default 3)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_days int := greatest(1, least(coalesce(p_days, 3), 31));
  v_algorithm constant int := 1;
  v_device record;
  v_today date;
  v_date date;
  v_sum jsonb;
  v_written int := 0;
  v_touched int := 0;
  v_complete int := 0;
  v_partial int := 0;
  v_degraded int := 0;
begin
  for v_device in
    select d.id,
           d.family_id,
           coalesce(nullif(d.timezone, ''), 'UTC') as timezone,
           (coalesce(d.created_at, now()) at time zone coalesce(nullif(d.timezone, ''), 'UTC'))::date as started
    from public.devices d
    -- Revoked phones are not rolled up: they are not reporting, and a growing column of
    -- 'degraded' rows for a phone that left the family is not a fact worth storing.
    where d.enrollment_state = 'active'
    order by d.id
  loop
    v_today := (now() at time zone v_device.timezone)::date;

    for i in 0 .. (v_days - 1) loop
      v_date := v_today - i;
      if v_date < v_device.started then
        continue;
      end if;

      v_sum := public.daily_summary_compute(v_device.id, v_date);

      insert into public.daily_summaries (
        family_id, device_id, local_date, timezone,
        total_foreground_seconds, top_apps, completeness, aggregation_version, bucket_rows)
      values (
        v_device.family_id, v_device.id, v_date, v_device.timezone,
        (v_sum ->> 'total_foreground_seconds')::int,
        v_sum -> 'top_apps',
        v_sum ->> 'completeness',
        v_algorithm,
        (v_sum ->> 'bucket_rows')::int)
      on conflict (device_id, local_date, aggregation_version) do update
        set total_foreground_seconds = excluded.total_foreground_seconds,
            top_apps = excluded.top_apps,
            completeness = excluded.completeness,
            bucket_rows = excluded.bucket_rows,
            timezone = excluded.timezone,
            computed_at = now()
        -- Only when the day actually changed. An hourly job that rewrites 40 unchanged
        -- rows an hour is 1,000 dead tuples a day per device on a free tier.
        where public.daily_summaries.total_foreground_seconds is distinct from excluded.total_foreground_seconds
           or public.daily_summaries.top_apps is distinct from excluded.top_apps
           or public.daily_summaries.completeness is distinct from excluded.completeness
           or public.daily_summaries.timezone is distinct from excluded.timezone;

      get diagnostics v_touched = row_count;
      v_written := v_written + v_touched;

      case v_sum ->> 'completeness'
        when 'complete' then v_complete := v_complete + 1;
        when 'partial' then v_partial := v_partial + 1;
        else v_degraded := v_degraded + 1;
      end case;
    end loop;
  end loop;

  return jsonb_build_object(
    'days', v_days,
    'summaries', v_written,
    'complete', v_complete,
    'partial', v_partial,
    'degraded', v_degraded);
end;
$$;

revoke all on function public.job_rollup_daily_summaries_v1(int) from public, anon, authenticated;
grant execute on function public.job_rollup_daily_summaries_v1(int) to service_role;

-- ---------------------------------------------------------------------------
-- The read
--
-- Stored days come back as they were computed. *Today* is computed here, live, and
-- marked `provisional`: the rollup runs hourly, and a parent reading the page at 16:00
-- must not be shown last night's figure as if it were today's. One definition
-- (`daily_summary_compute`) feeds both, so the two numbers agree.
--
-- Only days that have reported something are returned for today; a day with nothing yet
-- is an absent day, and the portal draws it as no report rather than as zero.
-- ---------------------------------------------------------------------------
create or replace function public.rpc_family_daily_summaries_v1(p_family uuid, p_days int default 30)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_days int := greatest(1, least(coalesce(p_days, 30), 730));
  v_device record;
  v_today date;
  v_sum jsonb;
  v_rows jsonb := '[]'::jsonb;
  v_days_json jsonb;
begin
  perform public.require_family_role(p_family, array['owner', 'parent']);

  for v_device in
    select d.id,
           coalesce(nullif(d.timezone, ''), 'UTC') as timezone,
           (coalesce(d.created_at, now()) at time zone coalesce(nullif(d.timezone, ''), 'UTC'))::date as started
    from public.devices d
    where d.family_id = p_family
    order by d.created_at, d.id
  loop
    v_today := (now() at time zone v_device.timezone)::date;

    select coalesce(
             jsonb_agg(
               jsonb_build_object(
                 'local_date', s.local_date,
                 'total_foreground_seconds', s.total_foreground_seconds,
                 'top_apps', s.top_apps,
                 'completeness', s.completeness,
                 'summary_id', s.id,
                 'provisional', false)
               order by s.local_date),
             '[]'::jsonb)
      into v_days_json
    from public.daily_summaries s
    where s.device_id = v_device.id
      and s.local_date between v_today - (v_days - 1) and v_today - 1;

    if v_today >= v_device.started then
      v_sum := public.daily_summary_compute(v_device.id, v_today);
      if (v_sum ->> 'bucket_rows')::int > 0 then
        v_days_json := v_days_json || jsonb_build_array(
          jsonb_build_object(
            'local_date', v_today,
            'total_foreground_seconds', (v_sum ->> 'total_foreground_seconds')::int,
            'top_apps', v_sum -> 'top_apps',
            'completeness', v_sum ->> 'completeness',
            'summary_id', null,
            'provisional', true));
      end if;
    end if;

    v_rows := v_rows || jsonb_build_array(
      jsonb_build_object(
        'device_id', v_device.id,
        'timezone', v_device.timezone,
        'started_on', v_device.started,
        'days', v_days_json));
  end loop;

  return jsonb_build_object('days', v_days, 'devices', v_rows);
end;
$$;

revoke all on function public.rpc_family_daily_summaries_v1(uuid, int) from public, anon;
grant execute on function public.rpc_family_daily_summaries_v1(uuid, int) to authenticated;
