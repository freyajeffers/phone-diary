-- Repair the two guards 20261220140000 (S0-1B5 comms salt and consent) reset
-- while re-creating shared objects. Both are restorations of earlier, deliberate
-- protection, not new policy:
--
-- 1. comms_metadata's allowlist trigger was made ENABLE ALWAYS by 20261209220000
--    so a restore (session_replication_role = replica) still replays rows through
--    the meta allowlist. 20261220140000 dropped and re-created the trigger, which
--    reset it to the ordinary mode; re-enable it.
-- 2. rpc_record_consent_v1's capability map lost the `file_system` arm that
--    20261219140000 added, so a file-system consent is accepted with no check
--    that the phone actually holds the storage grant it reported.

begin;

alter table public.comms_metadata
  enable always trigger trg_comms_metadata_strip_bodies_v1;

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
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_id uuid;
  v_category text := btrim(p_category);
  v_capability text;
  v_now timestamptz := clock_timestamp();
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;
  if p_category is null or length(v_category) between 1 and 64 is not true then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;
  if not public.policy_category_allowed(v_category) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;
  if p_source not in ('onboarding', 'settings', 'server_policy') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED';
  end if;
  if p_enabled is distinct from true and v_category <> 'comms' then
    raise exception using errcode = 'PT409', message = 'CONSENT_REVOCATION_NOT_ALLOWED';
  end if;

  v_capability := case v_category
    when 'usage' then 'usage_access'
    when 'screen' then 'accessibility'
    when 'screen_text' then 'accessibility'
    when 'notifications' then 'notification_access'
    when 'notification_text' then 'notification_access'
    when 'location' then 'location'
    when 'location_coarse' then 'location'
    when 'location_precise' then 'location_precise'
    when 'file_system' then 'file_system'
    else null
  end;

  if p_enabled and v_capability is not null and not exists (
    select 1 from public.device_capabilities c
     where c.device_id = v_device and c.capability = v_capability
       and c.state = 'granted' and c.checked_at >= now() - interval '24 hours'
  ) then
    raise exception using errcode = 'PT409', message = 'PERMISSION_REQUIRED';
  end if;

  select family_id into v_family from public.devices where id = v_device;
  insert into public.permission_consents (
    family_id, device_id, category, disclosure_version, enabled, source,
    native_state, granted_at, revoked_at, created_at
  ) values (
    v_family, v_device, v_category, p_disclosure_version, p_enabled, p_source,
    p_native_state, case when p_enabled then v_now else null end,
    case when not p_enabled then v_now else null end, v_now
  ) returning id into v_id;

  perform public.append_audit(
    v_family, 'device', v_device,
    case when p_enabled then 'CONSENT_GRANTED' else 'CONSENT_REVOKED' end,
    'device', v_device,
    jsonb_build_object('category', v_category, 'disclosure_version', p_disclosure_version));

  return jsonb_build_object(
    'consent_id', v_id, 'category', v_category, 'enabled', p_enabled,
    'revoked', (not p_enabled)
  );
end;
$$;

revoke all on function public.rpc_record_consent_v1(text, boolean, integer, text, text)
  from public, anon, authenticated;
grant execute on function public.rpc_record_consent_v1(text, boolean, integer, text, text)
  to authenticated;

commit;
