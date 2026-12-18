-- Preserve the call-log contracts when the SMS audited-read migration replaces
-- shared capability and sensitive-read allowlists.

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
    'call_log', 'sms', 'sms_metadata'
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
  'usage_access, notification_access, accessibility, envelope_v2, call_log, sms, sms_metadata.';
grant execute on function public.rpc_report_capabilities_v1(jsonb) to authenticated;

-- Not granted to any API role: the readers call it as the owner. CREATE OR REPLACE
-- preserves this ACL when the function is merely replaced; re-asserting it here keeps the
-- migration self-contained if the function is ever dropped and recreated.
revoke all on function public.pd_sensitive_read_categories() from public, anon, authenticated;

create or replace function public.pd_sensitive_read_categories()
returns text[] language sql immutable set search_path = public, pg_temp
as $$ select array['diary', 'export', 'audit', 'location', 'calls', 'media', 'sms']::text[]; $$;
