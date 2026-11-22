-- device_stats — what this phone has actually been doing (§22.5)
--
-- A parent does not want the raw table; they want "is this working, and what does
-- the week look like". One RPC answers both, in the device's own timezone, because
-- "Tuesday" must mean the child's Tuesday and not UTC's.
--
-- Read-only and derived: no new capture, and nothing here is a new source of truth.

create or replace function public.rpc_device_stats_v1(p_device uuid, p_days int default 7)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_tz text;
  v_days int := greatest(1, least(coalesce(p_days, 7), 90));
  v_from timestamptz := now() - make_interval(days => greatest(1, least(coalesce(p_days, 7), 90)));
begin
  select family_id, coalesce(nullif(timezone, ''), 'UTC')
    into v_family, v_tz
  from public.devices where id = p_device;

  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  return jsonb_build_object(
    'days', v_days,
    'timezone', v_tz,

    -- One row per day that has activity; empty days are the portal's job to fill
    -- in, not the database's to invent.
    'daily', coalesce((
      select jsonb_agg(row_to_json(d)::jsonb order by d.local_date)
      from (
        select (e.observed_at at time zone v_tz)::date as local_date,
               count(*) as events,
               count(*) filter (where e.event_type = 'APP_FOREGROUND_STARTED') as app_opens,
               count(*) filter (where e.event_type = 'NOTIFICATION_POSTED') as notifications,
               count(*) filter (where e.event_type = 'LOCATION_SAMPLE') as locations,
               count(*) filter (where e.event_type = 'SCREEN_TEXT') as screen_texts,
               count(*) filter (where e.event_type like 'APP_%' and e.event_type <> 'APP_FOREGROUND_STARTED')
                 as app_changes
        from public.device_events e
        where e.device_id = p_device and e.observed_at >= v_from
        group by 1
      ) d
    ), '[]'::jsonb),

    -- The mix, so a parent can see whether they are getting what the policy asked
    -- for rather than assuming it.
    'mix', coalesce((
      select jsonb_object_agg(kind, n)
      from (
        select case
                 when e.event_type = 'NOTIFICATION_POSTED' then 'notifications'
                 when e.event_type = 'APP_FOREGROUND_STARTED' then 'app_opens'
                 when e.event_type in ('APP_INSTALLED','APP_UNINSTALLED','APP_UPDATED') then 'app_changes'
                 when e.event_type = 'LOCATION_SAMPLE' then 'locations'
                 when e.event_type = 'SCREEN_TEXT' then 'screen_texts'
                 else 'other'
               end as kind,
               count(*) as n
        from public.device_events e
        where e.device_id = p_device and e.observed_at >= v_from
        group by 1
      ) m
    ), '{}'::jsonb),

    -- Time per app comes from the platform's own counters, not from our events.
    'top_apps', coalesce((
      select jsonb_agg(row_to_json(t)::jsonb order by t.seconds desc)
      from (
        select u.package_name as package,
               max(a.label) as label,
               sum(u.foreground_seconds)::int as seconds
        from public.usage_buckets u
        left join public.device_apps a
          on a.device_id = u.device_id and a.package_name = u.package_name
        where u.device_id = p_device
          and u.local_date >= (now() at time zone v_tz)::date - v_days
        group by 1
        having sum(u.foreground_seconds) > 0
        order by 3 desc
        limit 8
      ) t
    ), '[]'::jsonb),

    -- Capture health: the difference between "nothing happened" and "nothing was
    -- recorded" is the whole reason a parent distrusts a diary.
    'health', jsonb_build_object(
      'last_event_at', (select max(observed_at) from public.device_events where device_id = p_device),
      'last_sync_at', (select last_seen_at from public.devices where id = p_device),
      -- How many apps the parent has excluded, which is real data. The count of
      -- events a block discarded is not stored anywhere yet: ingest drops them and
      -- returns the number to the device. Reporting a zero here would read as
      -- "your blocks caught nothing", so it is absent rather than invented.
      'blocked_apps', coalesce((
        select count(*) from public.app_capture_blocks where device_id = p_device), 0),
      'screen_texts', coalesce((
        select count(*) from public.device_events
        where device_id = p_device and observed_at >= v_from and event_type = 'SCREEN_TEXT'), 0),
      'unembedded', coalesce((
        select count(*)
        from public.device_events e
        left join public.event_embeddings m on m.event_row_id = e.id
        where e.device_id = p_device and e.observed_at >= v_from and m.event_row_id is null), 0))
  );
end;
$$;

revoke all on function public.rpc_device_stats_v1(uuid, int) from public, anon;
grant execute on function public.rpc_device_stats_v1(uuid, int) to authenticated;
