-- file_system capability — the phone may report its storage access
--
-- KB-FS-01 gave `file_system` a policy category and made consent recordable, with the
-- capability `case` mapped to nothing. That is fine for recording consent, but the phone
-- now has a permission to report, and `rpc_report_capabilities_v1` refuses the WHOLE
-- report when one name is unknown. So a phone that shipped this capability before the
-- server knew it would lose every other capability it reports, not only this one.
--
-- Two forward-only replacements, each rebuilt from its NEWEST body and changed in one
-- place. The repository has hit the failure this guards against before
-- (`20261209231500_s0_2a2_merge_integration_reverts.sql`): a `create or replace` written
-- against an older body silently drops whatever was added in between.
--
--   1. `rpc_report_capabilities_v1` (newest: `20261218015837_retain_call_contracts.sql`):
--      the closed capability list gains `file_system` at the end. Every existing name
--      keeps its place, and the state vocabulary is untouched, so the Android reporter
--      sends `granted`/`denied` exactly as it does for `call_log`.
--   2. `rpc_record_consent_v1` (newest: `20261209231500_s0_2a2_merge_integration_reverts.sql`):
--      the capability `case` gains `when 'file_system' then 'file_system'`, so a consent
--      row for the category cannot be enabled while Android reports the media grant
--      missing. Everything else in that function is kept verbatim: the `location_coarse`
--      acceptance, the `comms` withdrawal branch, the audit append and the response shape.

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
    'usage_access', 'notification_access', 'accessibility', 'envelope_v2',
    'call_log', 'sms', 'sms_metadata',
    'file_system'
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

grant execute on function public.rpc_report_capabilities_v1(jsonb) to authenticated;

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

  -- `location_coarse` is a consent the school-calendar work added (20261209135000) and
  -- is deliberately not a policy category: a policy asks for a kind of collection, and
  -- both location granularities answer the same question. It is accepted here by name so
  -- the consent the child gives still has somewhere to land.
  if not (public.policy_category_allowed(v_category) or v_category = 'location_coarse') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unsupported consent category';
  end if;

  if p_source not in ('onboarding', 'settings', 'server_policy') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'source must be onboarding, settings, or server_policy';
  end if;

  if p_enabled is distinct from true and v_category <> 'comms' then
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
    when 'location_coarse' then 'location'
    -- The one line this migration adds: a filesystem consent is gated on the phone
    -- actually holding the media/storage grant it reported.
    when 'file_system' then 'file_system'
    else null
  end;

  if p_enabled is distinct from true then
    -- Withdrawal: append an explicit "off" row and stop. The new row is the newest one, so
    -- every reader of `permission_consents` — the comms gate included — sees the decision
    -- without any of them needing to know about this branch.
    select family_id into v_family from public.devices where id = v_device;

    insert into public.permission_consents (
      family_id, device_id, category, disclosure_version, enabled, source, native_state,
      granted_at, revoked_at, created_at
    ) values (
      v_family, v_device, v_category, p_disclosure_version, false, p_source,
      p_native_state, null, clock_timestamp(), clock_timestamp()
    )
    returning id into v_id;

    perform public.append_audit(
      v_family, 'device', v_device, 'CONSENT_REVOKED', 'device', v_device,
      jsonb_build_object('category', v_category, 'disclosure_version', p_disclosure_version));

    return jsonb_build_object(
      'consent_id', v_id, 'category', v_category, 'enabled', false, 'revoked', true);
  end if;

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
