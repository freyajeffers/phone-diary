-- SS-06 follow-up: derive historical snapshot presence from the durable snapshot row.
-- Inline event payload fields are intentionally redacted by the consent trigger.

create or replace function public.rpc_activity_v1(
  p_device uuid,
  p_limit integer default 100
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = public, pg_temp
as $function$
declare
  v_family uuid;
  v_result jsonb;
begin
  select d.family_id into v_family
  from public.devices d
  where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select coalesce(jsonb_agg(row_to_json(t)::jsonb order by t.observed_at desc), '[]'::jsonb)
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
      and e.event_type in (
        'APP_FOREGROUND_STARTED', 'APP_FOREGROUND_ENDED',
        'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED',
        'NOTIFICATION_POSTED', 'SCREEN_TEXT',
        'SCREEN_ON', 'SCREEN_OFF', 'UNLOCK', 'LOCK', 'BOOT',
        'LIMIT_REACHED')
    order by e.observed_at desc
    limit greatest(1, least(p_limit, 500))
  ) t;

  perform public.pd_audit_sensitive_read(
    v_family, p_device, 'diary', jsonb_array_length(v_result), null);

  return v_result;
end;
$function$;
