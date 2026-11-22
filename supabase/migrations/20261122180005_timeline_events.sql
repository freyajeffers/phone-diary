-- timeline_events — screen, lock, boot, and session end belong in the diary
--
-- The four events that explain a diary's silences. "Asleep at 23:10" answers why
-- nothing happened after it; a boot at 06:40 explains the gap before. Without
-- them a parent sees holes and cannot tell a quiet phone from a withheld one.
--
-- The vocabulary already allowed these types (20261122070417). What was missing is
-- their place in the timeline, and a way to read them as figures.

create or replace function public.rpc_activity_v1(p_device uuid, p_limit int default 100)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_result jsonb;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select coalesce(jsonb_agg(row_to_json(t)::jsonb order by t.observed_at desc), '[]'::jsonb)
    into v_result
  from (
    select e.event_type,
           coalesce(e.payload ->> 'package_name', e.payload ->> 'package') as package,
           e.payload ->> 'label' as label,
           e.payload ->> 'title' as title,
           e.payload ->> 'precision' as precision,
           (e.payload ->> 'duration_seconds')::int as duration_seconds,
           left(coalesce(e.payload ->> 'screen_text', e.payload ->> 'text', ''), 2048) as text,
           (e.payload ->> 'truncated')::boolean as truncated,
           e.observed_at
    from public.device_events e
    where e.device_id = p_device
      and e.event_type in (
        'APP_FOREGROUND_STARTED', 'APP_FOREGROUND_ENDED',
        'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED',
        'NOTIFICATION_POSTED', 'SCREEN_TEXT',
        'SCREEN_ON', 'SCREEN_OFF', 'UNLOCK', 'LOCK', 'BOOT')
    order by e.observed_at desc
    limit greatest(1, least(p_limit, 500))
  ) t;

  return v_result;
end;
$$;

revoke all on function public.rpc_activity_v1(uuid, int) from public, anon;
grant execute on function public.rpc_activity_v1(uuid, int) to authenticated;

-- ---------------------------------------------------------------------------
-- Screen and lock events are figures, not content: they belong in their own
-- summary rather than in "app activity" with a null package.
-- ---------------------------------------------------------------------------
create or replace function public.rpc_device_rhythm_v1(p_device uuid, p_days int default 7)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_from timestamptz;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  v_from := now() - make_interval(days => greatest(1, least(p_days, 90)));

  return jsonb_build_object(
    'from', v_from,
    'unlocks', coalesce((select count(*) from public.device_events
                         where device_id = p_device and event_type = 'UNLOCK'
                           and observed_at >= v_from), 0),
    'screen_on', coalesce((select count(*) from public.device_events
                           where device_id = p_device and event_type = 'SCREEN_ON'
                             and observed_at >= v_from), 0),
    'boots', coalesce((select count(*) from public.device_events
                       where device_id = p_device and event_type = 'BOOT'
                         and observed_at >= v_from), 0),
    'first_unlock_at', (select min(observed_at) from public.device_events
                        where device_id = p_device and event_type = 'UNLOCK'
                          and observed_at >= v_from),
    'last_screen_on_at', (select max(observed_at) from public.device_events
                          where device_id = p_device and event_type = 'SCREEN_ON'
                            and observed_at >= v_from),
    -- Session length is the number a parent actually reads: "four hours on one
    -- app" lands harder than forty opens.
    'longest_sessions', coalesce((
      select jsonb_agg(row_to_json(t)::jsonb order by t.seconds desc)
      from (
        select e.payload ->> 'package_name' as package,
               max(e.payload ->> 'label') as label,
               max((e.payload ->> 'duration_seconds')::int) as seconds
        from public.device_events e
        where e.device_id = p_device
          and e.event_type = 'APP_FOREGROUND_ENDED'
          and e.observed_at >= v_from
          and (e.payload ->> 'duration_seconds') is not null
        group by 1
        order by 3 desc
        limit 5
      ) t
    ), '[]'::jsonb)
  );
end;
$$;

revoke all on function public.rpc_device_rhythm_v1(uuid, int) from public, anon;
grant execute on function public.rpc_device_rhythm_v1(uuid, int) to authenticated;
