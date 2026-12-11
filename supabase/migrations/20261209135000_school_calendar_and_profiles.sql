-- School-day calendars, opt-in place profiles, and study presets.
--
-- All three live inside the signed Ed25519 policy, so the server's job is not to store
-- them but to refuse a document the phone would have to guess at. The rules encoded here
-- are the same caps the portal's importer and the Android parser enforce, kept in one
-- place so a hand-written policy cannot carry a 4,000-row calendar the phone would spend a
-- minute scanning on every app switch.
--
-- Coarse location gains its own consent category. It maps to the `location` capability —
-- approximate permission is all a place profile needs — and it is deliberately not
-- `location_precise`: a family that wants "school profile when the phone is at school"
-- must not be made to grant precise tracking for it.
begin;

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
    'location', 'screen_text', 'location_precise', 'location_coarse'
  ) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unsupported consent category';
  end if;

  if p_source not in ('onboarding', 'settings', 'server_policy') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'source must be onboarding, settings, or server_policy';
  end if;

  -- Consent is an enable-only decision (20261203173000). A child can lose an Android
  -- capability, and that is reported through device_capabilities and the collection-gap
  -- projections; the device RPC must not turn a lost permission into a consent
  -- withdrawal or append a disabled row. This guard is repeated here because this
  -- function replaces that one, and a replacement that drops it silently re-opens
  -- revocation through the device channel.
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
    when 'location_coarse' then 'location'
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

-- ---------------------------------------------------------------------------
-- Small predicates the policy checks share
-- ---------------------------------------------------------------------------

create or replace function public.policy_iso_date(p_value text)
returns boolean
language plpgsql
immutable
as $function$
begin
  if p_value is null or p_value !~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$' then
    return false;
  end if;
  perform p_value::date;
  return true;
exception when others then
  return false;
end;
$function$;

create or replace function public.policy_clock(p_value text)
returns boolean
language sql
immutable
as $function$
  select coalesce(p_value ~ '^([01][0-9]|2[0-3]):[0-5][0-9]$', false);
$function$;

create or replace function public.policy_number(p_value text)
returns boolean
language plpgsql
immutable
as $function$
begin
  if p_value is null then
    return false;
  end if;
  perform p_value::numeric;
  return true;
exception when others then
  return false;
end;
$function$;

revoke all on function public.policy_iso_date(text) from public, anon, authenticated;
revoke all on function public.policy_clock(text) from public, anon, authenticated;
revoke all on function public.policy_number(text) from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- Calendar, place profile, and study preset validation
-- ---------------------------------------------------------------------------

create or replace function public.policy_device_owner_schedule_issues(p_body jsonb)
returns jsonb
language plpgsql
immutable
as $function$
declare
  v_owner jsonb := p_body -> 'device_owner';
  v_issues jsonb := '[]'::jsonb;
  v_value jsonb;
  v_item jsonb;
  v_count integer;
begin
  if v_owner is null or jsonb_typeof(v_owner) <> 'object' then
    return v_issues;
  end if;

  -- Calendar: the shape the portal's importer writes and the phone's parser reads.
  v_value := v_owner -> 'calendar';
  if v_value is not null and v_value <> 'null'::jsonb then
    if jsonb_typeof(v_value) <> 'object' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.calendar', 'code', 'NOT_OBJECT', 'severity', 'error');
    else
      if jsonb_typeof(v_value -> 'exceptions') is distinct from 'array' then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.calendar.exceptions', 'code', 'NOT_ARRAY', 'severity', 'error');
      else
        v_count := jsonb_array_length(v_value -> 'exceptions');
        if v_count > 400 then
          v_issues := v_issues || jsonb_build_object(
            'path', 'device_owner.calendar.exceptions', 'code', 'TOO_MANY',
            'severity', 'error', 'count', v_count);
        end if;
        if exists (
          select 1
          from jsonb_array_elements(v_value -> 'exceptions') e
          where jsonb_typeof(e) <> 'object'
             or coalesce(e ->> 'kind', '') not in ('early_release', 'summer_break', 'no_school')
             or not public.policy_iso_date(e ->> 'start')
             or not public.policy_iso_date(coalesce(e ->> 'end', e ->> 'start'))
             or coalesce(e ->> 'end', e ->> 'start') < (e ->> 'start')
             or (e -> 'start_time' is not null and e -> 'start_time' <> 'null'::jsonb
                 and not public.policy_clock(e ->> 'start_time'))
             or (e -> 'end_time' is not null and e -> 'end_time' <> 'null'::jsonb
                 and not public.policy_clock(e ->> 'end_time'))
        ) then
          v_issues := v_issues || jsonb_build_object(
            'path', 'device_owner.calendar.exceptions', 'code', 'INVALID_EXCEPTION',
            'severity', 'error');
        end if;
      end if;
      if v_value -> 'early_release_end' is not null
         and v_value -> 'early_release_end' <> 'null'::jsonb
         and not public.policy_clock(v_value ->> 'early_release_end') then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.calendar.early_release_end', 'code', 'INVALID_TIME',
          'severity', 'error');
      end if;
    end if;
  end if;

  -- Place profiles: circles, not a trail. Coordinates are the family's own places.
  v_value := v_owner -> 'location_profiles';
  if v_value is not null and v_value <> 'null'::jsonb then
    if jsonb_typeof(v_value) <> 'object' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.location_profiles', 'code', 'NOT_OBJECT', 'severity', 'error');
    else
      if v_value -> 'enabled' is not null and jsonb_typeof(v_value -> 'enabled') <> 'boolean' then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.location_profiles.enabled', 'code', 'NOT_BOOLEAN', 'severity', 'error');
      end if;
      if v_value -> 'places' is not null then
        if jsonb_typeof(v_value -> 'places') <> 'array' then
          v_issues := v_issues || jsonb_build_object(
            'path', 'device_owner.location_profiles.places', 'code', 'NOT_ARRAY', 'severity', 'error');
        else
          v_count := jsonb_array_length(v_value -> 'places');
          if v_count > 12 then
            v_issues := v_issues || jsonb_build_object(
              'path', 'device_owner.location_profiles.places', 'code', 'TOO_MANY',
              'severity', 'error', 'count', v_count);
          end if;
          if exists (
            select 1
            from jsonb_array_elements(v_value -> 'places') p
            where jsonb_typeof(p) <> 'object'
               or coalesce(p ->> 'id', '') = ''
               or length(p ->> 'id') > 32
               or coalesce(p ->> 'profile', '') not in ('home', 'school', 'travel')
               or not public.policy_number(p ->> 'lat')
               or not public.policy_number(p ->> 'lon')
               or not public.policy_number(p ->> 'radius_m')
               or (p ->> 'lat')::numeric not between -90 and 90
               or (p ->> 'lon')::numeric not between -180 and 180
               or (p ->> 'radius_m')::numeric not between 100 and 5000
          ) then
            v_issues := v_issues || jsonb_build_object(
              'path', 'device_owner.location_profiles.places', 'code', 'INVALID_PLACE',
              'severity', 'error');
          end if;
        end if;
      end if;
      if v_value -> 'overlays' is not null then
        if jsonb_typeof(v_value -> 'overlays') <> 'object' then
          v_issues := v_issues || jsonb_build_object(
            'path', 'device_owner.location_profiles.overlays', 'code', 'NOT_OBJECT', 'severity', 'error');
        elsif exists (
          select 1 from jsonb_object_keys(v_value -> 'overlays') k
          where k not in ('home', 'school', 'travel')
        ) then
          v_issues := v_issues || jsonb_build_object(
            'path', 'device_owner.location_profiles.overlays', 'code', 'UNKNOWN_PROFILE',
            'severity', 'error');
        end if;
      end if;
    end if;
  end if;

  -- Study presets: bounded windows with a bounded allowlist.
  v_value := v_owner -> 'study_presets';
  if v_value is not null and v_value <> 'null'::jsonb then
    if jsonb_typeof(v_value) <> 'array' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'device_owner.study_presets', 'code', 'NOT_ARRAY', 'severity', 'error');
    else
      v_count := jsonb_array_length(v_value);
      if v_count > 8 then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.study_presets', 'code', 'TOO_MANY',
          'severity', 'error', 'count', v_count);
      end if;
      if exists (
        select 1
        from jsonb_array_elements(v_value) s
        where jsonb_typeof(s) <> 'object'
           or coalesce(btrim(s ->> 'id'), '') = ''
           or length(s ->> 'id') > 32
           or not public.policy_clock(s ->> 'start')
           or not public.policy_clock(s ->> 'end')
           or coalesce(s ->> 'start', '') = coalesce(s ->> 'end', '')
           or jsonb_typeof(s -> 'days') is distinct from 'array'
           or not exists (
             select 1
             from jsonb_array_elements_text(
               case when jsonb_typeof(s -> 'days') = 'array' then s -> 'days' else '[]'::jsonb end
             ) d
             where d in ('MO', 'TU', 'WE', 'TH', 'FR', 'SA', 'SU')
           )
           or exists (
             select 1
             from jsonb_array_elements_text(
               case when jsonb_typeof(s -> 'days') = 'array' then s -> 'days' else '[]'::jsonb end
             ) d
             where d not in ('MO', 'TU', 'WE', 'TH', 'FR', 'SA', 'SU')
           )
           or (
             jsonb_typeof(s -> 'packages') = 'array'
             and exists (
               select 1
               from jsonb_array_elements_text(s -> 'packages') p
               where p !~ '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$'
             )
           )
      ) then
        v_issues := v_issues || jsonb_build_object(
          'path', 'device_owner.study_presets', 'code', 'INVALID_PRESET', 'severity', 'error');
      end if;
    end if;
  end if;

  return v_issues;
end;
$function$;

revoke all on function public.policy_device_owner_schedule_issues(jsonb)
  from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- The validator that publishes call
-- ---------------------------------------------------------------------------

create or replace function public.rpc_validate_policy_v1(p_device uuid, p_body jsonb)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_issues jsonb := '[]'::jsonb;
  v_bad_budget int;
  v_bad_category int;
  v_required jsonb;
  v_pause_scope text;
  v_normalized jsonb;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if jsonb_typeof(p_body -> 'rules') is distinct from 'object' then
    v_issues := v_issues || jsonb_build_object(
      'path', 'rules', 'code', 'MISSING', 'severity', 'error');
  end if;

  if jsonb_typeof(p_body #> '{rules,apps}') is distinct from 'array' then
    v_issues := v_issues || jsonb_build_object(
      'path', 'rules.apps', 'code', 'MISSING', 'severity', 'error');
  end if;

  select count(*) into v_bad_budget
  from jsonb_array_elements(coalesce(p_body #> '{rules,apps}', '[]'::jsonb)) a
  where coalesce((a ->> 'daily_budget_seconds')::int, -1) not between 0 and 86400;

  if v_bad_budget > 0 then
    v_issues := v_issues || jsonb_build_object(
      'path', 'rules.apps[].daily_budget_seconds', 'code', 'BUDGET_RANGE',
      'severity', 'error', 'count', v_bad_budget);
  end if;

  if not exists (
    select 1 from jsonb_array_elements(coalesce(p_body #> '{rules,exceptions}', '[]'::jsonb)) e
    where e ->> 'kind' = 'emergency_calling'
  ) then
    v_issues := v_issues || jsonb_build_object(
      'path', 'rules.exceptions', 'code', 'EMERGENCY_REQUIRED', 'severity', 'error');
  end if;

  v_required := p_body #> '{rules,collection,required}';
  if v_required is not null then
    if jsonb_typeof(v_required) is distinct from 'array' then
      v_issues := v_issues || jsonb_build_object(
        'path', 'rules.collection.required', 'code', 'NOT_ARRAY', 'severity', 'error');
    else
      select count(*) into v_bad_category
      from jsonb_array_elements_text(v_required) c
      where not public.policy_category_allowed(c);
      if v_bad_category > 0 then
        v_issues := v_issues || jsonb_build_object(
          'path', 'rules.collection.required', 'code', 'UNKNOWN_CATEGORY',
          'severity', 'error', 'count', v_bad_category);
      end if;
    end if;
  end if;

  v_pause_scope := p_body #>> '{rules,pause,scope}';
  if v_pause_scope is not null and not public.policy_pause_scope_allowed(v_pause_scope) then
    v_issues := v_issues || jsonb_build_object(
      'path', 'rules.pause.scope', 'code', 'UNKNOWN_PAUSE_SCOPE', 'severity', 'error');
  end if;

  v_normalized := public.policy_device_owner_body(p_body);
  v_issues := v_issues || public.policy_capture_issues(p_body);
  v_issues := v_issues || public.policy_device_owner_issues(v_normalized);
  v_issues := v_issues || public.policy_device_owner_package_issues(p_device, v_normalized);
  v_issues := v_issues || public.policy_device_owner_schedule_issues(v_normalized);
  -- Read raw clocks as well as normalized policy fields so long windows are rejected.
  v_issues := v_issues || public.policy_schedule_span_issues(p_body);

  return jsonb_build_object(
    'valid', not exists (
      select 1 from jsonb_array_elements(v_issues) i where i ->> 'severity' = 'error'),
    'issues', v_issues);
end;
$$;

revoke all on function public.rpc_validate_policy_v1(uuid, jsonb) from public, anon;
grant execute on function public.rpc_validate_policy_v1(uuid, jsonb) to authenticated;

commit;
