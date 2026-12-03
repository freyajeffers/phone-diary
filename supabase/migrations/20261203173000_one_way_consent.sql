-- Consent is an enable-only decision.
--
-- A child can lose an Android capability, which is reported through
-- device_capabilities and collection-gap projections. The device consent RPC
-- must not turn that platform state into a consent withdrawal or append a
-- disabled consent row.

create or replace function public.rpc_record_consent_v1(
  p_category text,
  p_enabled boolean,
  p_disclosure_version integer default 1,
  p_source text default 'settings',
  p_native_state text default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $function$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_id uuid;
  v_category text := btrim(p_category);
  v_capability text;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if p_category is null or length(v_category) between 1 and 64 is not true then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'category required';
  end if;

  if v_category not in (
    'usage', 'screen', 'notifications', 'notification_text',
    'location', 'screen_text', 'location_precise'
  ) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unsupported consent category';
  end if;

  if p_source not in ('onboarding', 'settings', 'server_policy') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'source must be onboarding, settings, or server_policy';
  end if;

  if p_enabled is distinct from true then
    raise exception using errcode = 'PT409', message = 'CONSENT_REVOCATION_NOT_ALLOWED',
      detail = 'consent is enable-only; report lost Android access as a capability gap';
  end if;

  v_capability := case v_category
    when 'usage' then 'usage_access'
    when 'screen' then 'accessibility'
    when 'screen_text' then 'accessibility'
    when 'notifications' then 'notification_access'
    when 'notification_text' then 'notification_access'
    when 'location' then 'location'
    when 'location_precise' then 'location_precise'
    else null
  end;

  if v_capability is not null and not exists (
    select 1
    from public.device_capabilities c
    where c.device_id = v_device
      and c.capability = v_capability
      and c.state = 'granted'
      and c.checked_at >= now() - interval '24 hours'
  ) then
    raise exception using errcode = 'PT409', message = 'PERMISSION_REQUIRED',
      detail = format('consent cannot be enabled before %s is granted', v_capability);
  end if;

  select family_id into v_family from public.devices where id = v_device;

  insert into public.permission_consents (
    family_id, device_id, category, disclosure_version, enabled, source, native_state,
    granted_at, created_at
  ) values (
    v_family, v_device, v_category, p_disclosure_version, true, p_source,
    p_native_state, clock_timestamp(), clock_timestamp()
  )
  returning id into v_id;

  perform public.append_audit(
    v_family, 'device', v_device,
    'CONSENT_GRANTED',
    'device', v_device,
    jsonb_build_object('category', v_category, 'disclosure_version', p_disclosure_version));

  return jsonb_build_object('consent_id', v_id, 'category', v_category, 'enabled', true);
end;
$function$;

grant execute on function public.rpc_record_consent_v1(text, boolean, integer, text, text)
  to authenticated;
