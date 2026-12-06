-- Location has three answers, not one, and the third needed a name.
--
-- `location` says the app may read a position; the phone's Location switch is a separate
-- refusal that reports as `unavailable` on the same row. The third case has nowhere to
-- live in that pair: the permission is granted, the switch is on, and Android still reads
-- nothing from a sync that runs with the app closed because the grant is "while using the
-- app" only. Folding it into `location` would have to mark a working foreground grant as
-- not-granted, and `rpc_record_consent_v1` treats anything but `granted` as a reason to
-- refuse enabling the category — one missing setting would have stopped a family turning
-- location collection on at all.
--
-- So it is its own capability: `granted` or `denied`, no consent category, no gate. The
-- phone sends it in a second call (CapabilityReporter.OPTIONAL_CAPABILITIES) so a server
-- that has not run this migration yet still receives every capability it already knows.

create or replace function public.rpc_report_capabilities_v1(p_capabilities jsonb)
returns jsonb
language plpgsql
security definer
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
    'usage_access', 'notification_access', 'accessibility'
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
  'Capabilities the device reports as grants: location, location_precise, '
  'location_background, usage_access, notification_access, accessibility. Device ownership '
  'travels in devices.info instead.';

grant execute on function public.rpc_report_capabilities_v1(jsonb) to authenticated;
