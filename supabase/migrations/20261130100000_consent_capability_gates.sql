-- Consent capability gates and collection gap classification.
-- Forward-only remediation for the capability report and collection status APIs.

-- Enabling consent is allowed only when the phone has a current, granted
-- platform capability. Withdrawals remain unconditional and append-only.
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

-- Return the policy categories and four independently useful classifications:
-- consent_gaps, permission_gaps, their union, and delivery awaiting. The
-- notifications category continues to use notification_text consent for
-- compatibility with the pre-existing API contract.
create or replace function public.device_collection_gaps(p_device uuid)
returns jsonb
language plpgsql
stable security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_family uuid;
  v_required jsonb;
  v_consent_gaps jsonb;
  v_permission_gaps jsonb;
  v_unsatisfied jsonb;
  v_awaiting jsonb;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select pr.body #> '{rules,collection,required}'
    into v_required
  from public.policy_revisions pr
  where pr.device_id = p_device
  order by pr.revision desc
  limit 1;
  v_required := coalesce(v_required, '[]'::jsonb);

  with required as (
    select value as category, ordinality as ord
    from jsonb_array_elements_text(v_required) with ordinality
  ), latest_consent as (
    select r.category, r.ord, c.enabled
    from required r
    left join lateral (
    select pc.enabled
    from public.permission_consents pc
    where pc.device_id = p_device
    and pc.category = r.category
    order by pc.created_at desc, pc.id desc
    limit 1
    ) c on true
  )
  select coalesce(jsonb_agg(category order by ord), '[]'::jsonb)
    into v_consent_gaps
  from latest_consent
  where enabled is distinct from true;

  with required as (
    select value as category, ordinality as ord
    from jsonb_array_elements_text(v_required) with ordinality
  ), capability_state as (
    select r.category, r.ord,
      case r.category
        when 'usage' then 'usage_access'
        when 'screen' then 'accessibility'
        when 'screen_text' then 'accessibility'
        when 'notifications' then 'notification_access'
        when 'notification_text' then 'notification_access'
        when 'location' then 'location'
        when 'location_precise' then 'location_precise'
        else null
      end as capability
    from required r
  )
  select coalesce(jsonb_agg(category order by ord), '[]'::jsonb)
    into v_permission_gaps
  from capability_state s
  where s.capability is not null
    and not exists (
      select 1
      from public.device_capabilities dc
      where dc.device_id = p_device
        and dc.capability = s.capability
        and dc.state = 'granted'
        and dc.checked_at >= now() - interval '24 hours'
    );

  with required as (
    select value as category, ordinality as ord
    from jsonb_array_elements_text(v_required) with ordinality
  ), gaps as (
    select category, ord from required
    where category in (select jsonb_array_elements_text(v_consent_gaps))
       or category in (select jsonb_array_elements_text(v_permission_gaps))
  )
  select coalesce(jsonb_agg(category order by ord), '[]'::jsonb)
    into v_unsatisfied
  from gaps;

  with required as (
    select value as category, ordinality as ord
    from jsonb_array_elements_text(v_required) with ordinality
  )
  select coalesce(jsonb_agg(r.category order by r.category), '[]'::jsonb)
    into v_awaiting
  from required r
  where r.category not in (select jsonb_array_elements_text(v_consent_gaps))
    and r.category not in (select jsonb_array_elements_text(v_permission_gaps))
    and not exists (
      select 1
      from public.device_events e
      where e.device_id = p_device
        and e.observed_at >= now() - interval '24 hours'
        and case r.category
          when 'screen' then e.event_type in ('SCREEN_ON', 'SCREEN_OFF', 'UNLOCK', 'LOCK')
          when 'notifications' then e.event_type = 'NOTIFICATION_POSTED'
          when 'notification_text' then e.event_type = 'NOTIFICATION_POSTED'
          when 'screen_text' then e.event_type = 'SCREEN_TEXT'
          when 'location' then e.event_type = 'LOCATION_SAMPLE'
          when 'location_precise' then e.event_type = 'LOCATION_SAMPLE'
          when 'usage' then false
          else e.consent_category = r.category
        end
    )
    and (r.category <> 'usage' or not exists (
      select 1 from public.usage_buckets u
      where u.device_id = p_device and u.local_date >= current_date - 1
    ));

  return jsonb_build_object(
    'required', v_required,
    'consent_gaps', v_consent_gaps,
    'permission_gaps', v_permission_gaps,
    'unsatisfied', v_unsatisfied,
    'awaiting', v_awaiting
  );
end;
$function$;

grant execute on function public.device_collection_gaps(uuid) to authenticated;

-- Device-facing read of the latest append-only consent projection. The phone
-- never receives table privileges; it needs this RPC to avoid duplicating a
-- successful consent row on every sync while still recovering after a reset.
create or replace function public.rpc_get_device_consents_v1()
returns jsonb
language plpgsql
stable security definer
set search_path = public, pg_temp
as $function$
declare
  v_device uuid := public.current_device_id();
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  return coalesce(
    (
      select jsonb_object_agg(
        latest.category,
        jsonb_build_object(
          'enabled', latest.enabled,
          'native_state', latest.native_state,
          'disclosure_version', latest.disclosure_version
        )
      )
      from (
        select distinct on (pc.category)
          pc.category,
          pc.enabled,
          pc.native_state,
          pc.disclosure_version
        from public.permission_consents pc
        where pc.device_id = v_device
        order by pc.category, pc.created_at desc, pc.id desc
      ) latest
    ),
    '{}'::jsonb
  );
end;
$function$;

revoke all on function public.rpc_get_device_consents_v1() from public, anon;
grant execute on function public.rpc_get_device_consents_v1() to authenticated;
