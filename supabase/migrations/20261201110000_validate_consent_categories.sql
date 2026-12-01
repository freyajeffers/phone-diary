-- Validate consent categories against the shared collection contract.
--
-- The existing consent RPC already enforces current platform capability grants.
-- This forward-only replacement also rejects arbitrary category strings so an
-- old or buggy client cannot create consent rows the policy and gap APIs ignore.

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

  if p_enabled then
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
  end if;

  select family_id into v_family from public.devices where id = v_device;

  insert into public.permission_consents (
    family_id, device_id, category, disclosure_version, enabled, source, native_state,
    granted_at, created_at
  ) values (
    v_family, v_device, v_category, p_disclosure_version, p_enabled, p_source,
    p_native_state, case when p_enabled then clock_timestamp() else null end, clock_timestamp()
  )
  returning id into v_id;

  perform public.append_audit(
    v_family, 'device', v_device,
    case when p_enabled then 'CONSENT_GRANTED' else 'CONSENT_WITHDRAWN' end,
    'device', v_device,
    jsonb_build_object('category', v_category, 'disclosure_version', p_disclosure_version));

  return jsonb_build_object('consent_id', v_id, 'category', v_category, 'enabled', p_enabled);
end;
$function$;

grant execute on function public.rpc_record_consent_v1(text, boolean, integer, text, text)
  to authenticated;

comment on function public.device_collection_gaps(uuid) is
  'Classifies independent consent, capability, and delivery gaps for each policy collection category.';
