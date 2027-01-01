-- Seamless full diary history (live + archived via public.all_device_events)
-- with optional date-range windowing and offset pagination for day-segmented views.
--
-- Preserves the exact original signatures of rpc_read_diary_v1(uuid, integer, text[])
-- and rpc_activity_v1(uuid, integer, text[], boolean) for backward compatibility and
-- pgTAP role/catalog contracts, while adding rpc_read_diary_v2 and rpc_activity_v2
-- with optional p_from, p_to, and p_offset parameters.

create or replace function public.rpc_read_diary_v2(
  p_device uuid,
  p_limit integer default 100,
  p_types text[] default null,
  p_from timestamptz default null,
  p_to timestamptz default null,
  p_offset integer default 0
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = pg_catalog, public
as $$
declare
  v_family uuid;
  v_entries jsonb;
  v_offset integer := greatest(0, coalesce(p_offset, 0));
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if p_limit is null or p_limit < 1 or p_limit > 500 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'limit must be between 1 and 500';
  end if;

  select coalesce(jsonb_agg(entry order by entry ->> 'latest_at' desc), '[]'::jsonb)
    into v_entries
  from (
    select jsonb_build_object(
             'notification_key', coalesce(e.payload ->> 'notification_key', e.event_id::text),
             'package', e.payload ->> 'package',
             'group_key', e.payload ->> 'group_key',
             'category', e.payload ->> 'category',
             'latest_at', max(e.observed_at),
             'updates', count(*),
             'latest', (array_agg(e.payload order by e.observed_at desc))[1]
           ) as entry
    from public.all_device_events e
    where e.device_id = p_device
      and e.event_type = 'NOTIFICATION_POSTED'
      and (p_types is null or e.event_type = any(p_types))
      and (p_from is null or e.observed_at >= p_from)
      and (p_to is null or e.observed_at < p_to)
    group by coalesce(e.payload ->> 'notification_key', e.event_id::text),
             e.payload ->> 'package',
             e.payload ->> 'group_key',
             e.payload ->> 'category'
    order by max(e.observed_at) desc
    limit p_limit
    offset v_offset
  ) grouped;

  perform public.pd_audit_sensitive_read(
    v_family, p_device, 'diary', jsonb_array_length(v_entries), null);

  return v_entries;
end;
$$;

revoke all on function public.rpc_read_diary_v2(uuid, integer, text[], timestamptz, timestamptz, integer)
  from public, anon, authenticated;
grant execute on function public.rpc_read_diary_v2(uuid, integer, text[], timestamptz, timestamptz, integer)
  to authenticated;

create or replace function public.rpc_read_diary_v1(
  p_device uuid,
  p_limit integer default 100,
  p_types text[] default null
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = pg_catalog, public
as $$
begin
  return public.rpc_read_diary_v2(p_device, p_limit, p_types, null, null, 0);
end;
$$;

revoke all on function public.rpc_read_diary_v1(uuid, integer, text[])
  from public, anon, authenticated;
grant execute on function public.rpc_read_diary_v1(uuid, integer, text[])
  to authenticated;

create or replace function public.rpc_activity_v2(
  p_device uuid,
  p_limit integer default 100,
  p_types text[] default null,
  p_has_snapshot boolean default null,
  p_from timestamptz default null,
  p_to timestamptz default null,
  p_offset integer default 0
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = pg_catalog, public
as $function$
declare
  v_family uuid;
  v_result jsonb;
  v_offset integer := greatest(0, coalesce(p_offset, 0));
begin
  select d.family_id into v_family
  from public.devices d
  where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select coalesce(jsonb_agg(row_to_json(t)::jsonb order by t.observed_at desc, t.event_id desc), '[]'::jsonb)
    into v_result
  from (
    select e.event_id,
           e.event_type,
           coalesce(e.payload ->> 'package_name', e.payload ->> 'package') as package,
           e.payload ->> 'label' as label,
           e.payload ->> 'title' as title,
           e.payload ->> 'precision' as precision,
           (e.payload ->> 'duration_seconds')::int as duration_seconds,
           left(coalesce(e.payload ->> 'screen_text', e.payload ->> 'text', ''), 2048) as text,
           case
             when e.payload ->> 'truncated' in ('true', 'false')
               then (e.payload ->> 'truncated')::boolean
             else false
           end as truncated,
           exists (
             select 1
             from public.screen_snapshots s
             where s.device_id = e.device_id
               and s.event_id = e.event_id
               and s.family_id = e.family_id
               and s.observed_at = e.observed_at
           ) as had_snapshot,
           exists (
             select 1
             from public.screen_snapshots s
             where s.device_id = e.device_id
               and s.event_id = e.event_id
               and s.family_id = e.family_id
               and s.observed_at = e.observed_at
               and s.expires_at > now()
           ) as has_snapshot,
           e.observed_at
    from public.all_device_events e
    where e.device_id = p_device
      and (p_from is null or e.observed_at >= p_from)
      and (p_to is null or e.observed_at < p_to)
      and (
        case
          when p_types is not null then e.event_type = any(p_types)
          else e.event_type in (
            'APP_FOREGROUND_STARTED', 'APP_FOREGROUND_ENDED',
            'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED',
            'NOTIFICATION_POSTED', 'SCREEN_TEXT',
            'SCREEN_ON', 'SCREEN_OFF', 'UNLOCK', 'LOCK', 'BOOT',
            'LIMIT_REACHED')
        end)
      and (
        p_has_snapshot is null
        or (
          p_has_snapshot
          and exists (
            select 1
            from public.screen_snapshots s
            where s.device_id = e.device_id
              and s.event_id = e.event_id
              and s.family_id = e.family_id
              and s.observed_at = e.observed_at
              and s.expires_at > now())
        )
        or (
          not p_has_snapshot
          and not exists (
            select 1
            from public.screen_snapshots s
            where s.device_id = e.device_id
              and s.event_id = e.event_id
              and s.family_id = e.family_id
              and s.observed_at = e.observed_at
              and s.expires_at > now())
        )
      )
    order by e.observed_at desc, e.event_id desc
    limit greatest(1, least(p_limit, 500))
    offset v_offset
  ) t;

  perform public.pd_audit_sensitive_read(
    v_family, p_device, 'diary', jsonb_array_length(v_result), null);

  return v_result;
end;
$function$;

revoke all on function public.rpc_activity_v2(uuid, integer, text[], boolean, timestamptz, timestamptz, integer)
  from public, anon, authenticated;
grant execute on function public.rpc_activity_v2(uuid, integer, text[], boolean, timestamptz, timestamptz, integer)
  to authenticated;

create or replace function public.rpc_activity_v1(
  p_device uuid,
  p_limit integer default 100,
  p_types text[] default null,
  p_has_snapshot boolean default null
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = pg_catalog, public
as $function$
begin
  return public.rpc_activity_v2(p_device, p_limit, p_types, p_has_snapshot, null, null, 0);
end;
$function$;

revoke all on function public.rpc_activity_v1(uuid, integer, text[], boolean)
  from public, anon, authenticated;
grant execute on function public.rpc_activity_v1(uuid, integer, text[], boolean)
  to authenticated;

-- Audit keyset-paginated device event reads directly in rpc_export_device_events_v2
-- so direct callers (such as the on-device diary history viewer) are recorded in the
-- sensitive-read audit trail, while keeping rpc_export_device_events_v1 free of double audits.
create or replace function public.rpc_export_device_events_v2(
  p_from timestamptz default now() - interval '7 days',
  p_to timestamptz default now(),
  p_limit integer default 5000,
  p_after_observed_at timestamptz default null,
  p_after_event_id uuid default null)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $function$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_rows jsonb;
  v_total bigint;
  v_count int;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'this export is for the phone itself; a parent uses /f/…/export';
  end if;

  select d.family_id into v_family from public.devices d where d.id = v_device;
  if v_family is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if p_to <= p_from then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'the window ends before it starts';
  end if;

  if p_limit not between 1 and 10000 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'limit must be between 1 and 10000';
  end if;

  if (p_after_observed_at is null) <> (p_after_event_id is null) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'the cursor needs both observed_at and event_id';
  end if;

  select count(*) into v_total
  from public.all_device_events e
  where e.device_id = v_device
    and e.observed_at >= p_from
    and e.observed_at < p_to;

  select coalesce(jsonb_agg(row_to_json(t) order by t.observed_at, t.event_id), '[]'::jsonb),
         count(*)
    into v_rows, v_count
  from (
    select e.event_id,
           e.event_type,
           e.observed_at,
           e.recorded_at,
           e.status,
           e.consent_category,
           coalesce(e.payload ->> 'package_name', e.payload ->> 'package') as package,
           e.payload ->> 'label' as label,
           e.payload ->> 'title' as title,
           coalesce(e.payload ->> 'text', e.payload ->> 'screen_text') as text,
           e.payload ->> 'latitude' as latitude,
           e.payload ->> 'longitude' as longitude,
           e.payload ->> 'precision' as precision,
           e.archived
    from public.all_device_events e
    where e.device_id = v_device
      and e.observed_at >= p_from
      and e.observed_at < p_to
      and (p_after_observed_at is null
           or (e.observed_at, e.event_id) > (p_after_observed_at, p_after_event_id))
    order by e.observed_at, e.event_id
    limit p_limit
  ) t;

  perform public.pd_audit_device_export(v_family, v_device, v_count);

  return jsonb_build_object(
    'device_id', v_device,
    'requested_from', p_from,
    'requested_to', p_to,
    'actual_from', (select min((r ->> 'observed_at')::timestamptz) from jsonb_array_elements(v_rows) r),
    'actual_to', (select max((r ->> 'observed_at')::timestamptz) from jsonb_array_elements(v_rows) r),
    'total_matching_rows', v_total,
    'returned', v_count,
    'truncated', v_count < v_total,
    'next_cursor', case when v_count > 0 then jsonb_build_object(
      'observed_at', (v_rows -> -1 ->> 'observed_at'),
      'event_id', (v_rows -> -1 ->> 'event_id')) else null end,
    'limit', p_limit,
    'count', v_count,
    'rows', v_rows);
end;
$function$;

revoke all on function public.rpc_export_device_events_v2(timestamptz, timestamptz, integer, timestamptz, uuid)
  from public, anon, authenticated;
grant execute on function public.rpc_export_device_events_v2(timestamptz, timestamptz, integer, timestamptz, uuid)
  to authenticated;

create or replace function public.rpc_export_device_events_v1(
  p_from timestamptz default now() - interval '7 days',
  p_to timestamptz default now(),
  p_limit integer default 5000)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $function$
begin
  return public.rpc_export_device_events_v2(p_from, p_to, p_limit, null, null);
end;
$function$;

revoke all on function public.rpc_export_device_events_v1(timestamptz, timestamptz, integer)
  from public, anon, authenticated;
grant execute on function public.rpc_export_device_events_v1(timestamptz, timestamptz, integer)
  to authenticated;
