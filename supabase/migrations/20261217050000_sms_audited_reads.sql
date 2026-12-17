-- KB-SMS-01: SMS capability reporting and audited Class-D readers.

-- The SMS collector emits SMS_MESSAGE when the text category is enabled. Preserve the
-- existing closed event vocabulary while admitting that event.
create or replace function public.event_type_allowed(p_type text)
returns boolean
language sql
immutable
as $$
  select p_type in (
    'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED',
    'APP_FOREGROUND_STARTED', 'APP_FOREGROUND_ENDED',
    'NOTIFICATION_POSTED', 'SCREEN_TEXT', 'SCREEN_ON', 'SCREEN_OFF',
    'UNLOCK', 'LOCK', 'LOCATION_SAMPLE', 'BOOT',
    'DEVICE_HEARTBEAT', 'HEARTBEAT_COMPLETED', 'LIMIT_REACHED',
    'GUARD_ENABLED', 'GUARD_DISABLED',
    'SMS_METADATA', 'SMS_MESSAGE', 'SMS_TEXT', 'CALL_LOG',
    'VOICE_CHECK_IN', 'CAMERA_CHECK_IN', 'QUEUE_OVERFLOW', 'QUEUE_QUARANTINED',
    'EMERGENCY_STOP_COLLECTION', 'ADMIN_DEACTIVATE_REQUESTED', 'ADMIN_DEACTIVATED',
    'COLLECTION_RESUMED', 'REMOTE_LOCK_EXECUTED', 'REMOTE_WIPE_SCHEDULED',
    'REMOTE_WIPE_EXECUTED', 'REMOTE_WIPE_CANCELLED'
  );
$$;

comment on function public.event_type_allowed(text) is
  'The closed event vocabulary, including SMS metadata and captured SMS messages.';

-- Keep the full capability vocabulary from the latest envelope migration and add the
-- generic and metadata spellings used by SMS-capable clients.
create or replace function public.rpc_report_capabilities_v1(p_capabilities jsonb)
returns jsonb language plpgsql security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_device uuid := public.current_device_id();
  v_item jsonb;
  v_name text;
  v_state text;
  v_count integer := 0;
  v_known constant text[] := array[
    'location', 'location_precise', 'location_background',
    'usage_access', 'notification_access', 'accessibility', 'envelope_v2',
    'sms', 'sms_metadata'
  ];
  v_states constant text[] := array[
    'granted', 'denied', 'limited', 'unavailable', 'not_requested', 'policy_restricted'
  ];
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;
  if p_capabilities is null or jsonb_typeof(p_capabilities) <> 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'capabilities must be an array';
  end if;
  for v_item in select * from jsonb_array_elements(p_capabilities) loop
    v_name := v_item ->> 'capability';
    v_state := v_item ->> 'state';
    if v_name is null or not (v_name = any (v_known)) then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('unknown capability: %s', coalesce(v_name, '(null)'));
    end if;
    if v_state is null or not (v_state = any (v_states)) then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('unknown state for %s: %s', v_name, coalesce(v_state, '(null)'));
    end if;
    insert into public.device_capabilities as c (device_id, capability, state, checked_at)
    values (v_device, v_name, v_state, now())
    on conflict (device_id, capability) do update
      set state = excluded.state, checked_at = excluded.checked_at;
    v_count := v_count + 1;
  end loop;
  return jsonb_build_object('reported', v_count);
end;
$function$;

comment on function public.rpc_report_capabilities_v1(jsonb) is
  'Capabilities the device reports as grants: location, location_precise, location_background, '
  'usage_access, notification_access, accessibility, envelope_v2, sms, sms_metadata.';
grant execute on function public.rpc_report_capabilities_v1(jsonb) to authenticated;

create or replace function public.pd_sensitive_read_categories()
returns text[] language sql immutable set search_path = public, pg_temp
as $$ select array['diary', 'export', 'audit', 'location', 'media', 'sms']::text[]; $$;

create or replace function public.rpc_sms_threads_v1(
  p_device uuid, p_limit integer default 50, p_offset integer default 0
)
returns jsonb language plpgsql volatile security definer
set search_path = public, pg_temp
as $function$
declare
  v_family uuid;
  v_result jsonb;
begin
  select d.family_id into v_family from public.devices d where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);
  if p_limit is null or p_limit < 1 or p_limit > 500
     or p_offset is null or p_offset < 0 or p_offset > 1000000 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'limit must be 1..500 and offset must be 0..1000000';
  end if;
  with sms as (
    select e.id, e.observed_at,
           nullif(btrim(e.payload ->> 'address'), '') as peer_address,
           coalesce(nullif(e.payload ->> 'direction', ''), 'unknown') as direction,
           nullif(e.payload ->> 'text', '') as body
    from public.all_device_events e
    where e.device_id = p_device and e.event_type in ('SMS_MESSAGE', 'SMS_METADATA')
  ), grouped as (
    select peer_address, count(*)::integer as message_count, max(observed_at) as last_observed_at
    from sms where peer_address is not null group by peer_address
  ), latest as (
    select distinct on (peer_address) peer_address, observed_at, direction,
           left(body, 160) as snippet
    from sms where peer_address is not null order by peer_address, observed_at desc, id desc
  ), rows as (
    select jsonb_build_object(
      'peer_address', g.peer_address, 'last_observed_at', g.last_observed_at,
      'message_count', g.message_count, 'last_direction', l.direction,
      'last_snippet', l.snippet) as item
    from grouped g join latest l using (peer_address)
    order by g.last_observed_at desc, g.peer_address
    limit p_limit offset p_offset
  )
  select coalesce(jsonb_agg(item), '[]'::jsonb) into v_result from rows;
  perform public.pd_audit_sensitive_read(v_family, p_device, 'sms', jsonb_array_length(v_result), null);
  return v_result;
end;
$function$;

revoke all on function public.rpc_sms_threads_v1(uuid, integer, integer) from public, anon, authenticated;
grant execute on function public.rpc_sms_threads_v1(uuid, integer, integer) to authenticated;
comment on function public.rpc_sms_threads_v1(uuid, integer, integer) is
  'Audited owner/parent SMS conversation summaries; direct event-table reads remain closed.';

create or replace function public.rpc_sms_messages_v1(
  p_device uuid, p_peer text, p_limit integer default 50, p_offset integer default 0
)
returns jsonb language plpgsql volatile security definer
set search_path = public, pg_temp
as $function$
declare
  v_family uuid;
  v_peer text := nullif(btrim(p_peer), '');
  v_result jsonb;
begin
  select d.family_id into v_family from public.devices d where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);
  if v_peer is null or p_limit is null or p_limit < 1 or p_limit > 500
     or p_offset is null or p_offset < 0 or p_offset > 1000000 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'peer is required; limit must be 1..500 and offset must be 0..1000000';
  end if;
  select coalesce(jsonb_agg(jsonb_build_object(
    'id', x.id, 'direction', x.direction, 'observed_at', x.observed_at,
    'body', x.body, 'metadata_only', x.body is null
    ) order by x.observed_at asc, x.id asc), '[]'::jsonb)
  into v_result
  from (
    select e.id, e.observed_at,
           coalesce(nullif(e.payload ->> 'direction', ''), 'unknown') as direction,
           nullif(e.payload ->> 'text', '') as body
    from public.all_device_events e
    where e.device_id = p_device
      and e.event_type in ('SMS_MESSAGE', 'SMS_METADATA')
      and btrim(coalesce(e.payload ->> 'address', '')) = v_peer
    order by e.observed_at asc, e.id asc limit p_limit offset p_offset
  ) x;
  perform public.pd_audit_sensitive_read(v_family, p_device, 'sms', jsonb_array_length(v_result), null);
  return v_result;
end;
$function$;

revoke all on function public.rpc_sms_messages_v1(uuid, text, integer, integer) from public, anon, authenticated;
grant execute on function public.rpc_sms_messages_v1(uuid, text, integer, integer) to authenticated;
comment on function public.rpc_sms_messages_v1(uuid, text, integer, integer) is
  'Audited owner/parent chronological SMS messages; metadata_only is true when text was not captured.';
