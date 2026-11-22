-- notification_consent — the gate, enforced where it counts
--
-- Notification text is the most invasive thing this product can collect: it is
-- other people's words, arriving on a child's phone. The decision was to offer
-- it, off by default, behind an explicit consent record.
--
-- A device could simply claim consent, so the server checks the record itself
-- and strips text from any event whose device has not granted it. The device
-- displaying a toggle is a courtesy; this is the control.

-- ---------------------------------------------------------------------------
-- Recording consent
-- ---------------------------------------------------------------------------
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
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if p_category is null or length(btrim(p_category)) between 1 and 64 is not true then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'category required';
  end if;

  if p_source not in ('onboarding', 'settings', 'server_policy') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'source must be onboarding, settings, or server_policy';
  end if;

  select family_id into v_family from public.devices where id = v_device;

  -- Append-only: the current state is the latest row, so a withdrawal is
  -- visible in history rather than overwriting the fact that it was granted.
  insert into public.permission_consents (
    family_id, device_id, category, disclosure_version, enabled, source, native_state, granted_at
  ) values (
    v_family, v_device, btrim(p_category), p_disclosure_version, p_enabled, p_source,
    p_native_state, case when p_enabled then now() else null end
  )
  returning id into v_id;

  perform public.append_audit(
    v_family, 'device', v_device,
    case when p_enabled then 'CONSENT_GRANTED' else 'CONSENT_WITHDRAWN' end,
    'device', v_device,
    jsonb_build_object('category', p_category, 'disclosure_version', p_disclosure_version));

  return jsonb_build_object('consent_id', v_id, 'category', btrim(p_category), 'enabled', p_enabled);
end;
$$;

revoke all on function public.rpc_record_consent_v1(text, boolean, integer, text, text)
  from public, anon;
grant execute on function public.rpc_record_consent_v1(text, boolean, integer, text, text)
  to authenticated;

-- ---------------------------------------------------------------------------
-- Ingest now enforces the gate
-- ---------------------------------------------------------------------------
create or replace function public.rpc_ingest_events_v1(p_batch jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_count int;
  v_accepted int;
  v_text_allowed boolean;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_batch) is distinct from 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'batch must be an array';
  end if;

  v_count := jsonb_array_length(p_batch);
  if v_count = 0 then
    return jsonb_build_object('accepted', 0, 'rejected', 0);
  end if;
  if v_count > 500 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'max 500 events per batch';
  end if;

  select family_id into v_family from public.devices where id = v_device;

  -- The latest consent row wins. Missing means not granted, which is the safe
  -- default for the most invasive category.
  select c.enabled into v_text_allowed
  from public.permission_consents c
  where c.device_id = v_device and c.category = 'notification_text'
  order by c.created_at desc
  limit 1;

  v_text_allowed := coalesce(v_text_allowed, false);

  with incoming as (
    select *
    from jsonb_to_recordset(p_batch) as x(
      event_id uuid,
      event_type text,
      schema_version int,
      observed_at timestamptz,
      recorded_at timestamptz,
      timezone text,
      status text,
      source text,
      consent_category text,
      consent_version int,
      policy_revision int,
      payload jsonb
    )
  ), inserted as (
    insert into public.device_events (
      family_id, device_id, event_id, event_type, schema_version,
      observed_at, recorded_at, timezone, status, source,
      consent_category, consent_version, policy_revision, payload,
      retention_expires_at
    )
    select v_family, v_device, i.event_id, i.event_type, coalesce(i.schema_version, 1),
           i.observed_at, coalesce(i.recorded_at, i.observed_at), i.timezone,
           coalesce(i.status, 'observed'), coalesce(i.source, 'device'),
           i.consent_category, i.consent_version, i.policy_revision,
           -- Text without consent is dropped here, not discarded with the whole
           -- event: the fact that an app notified is still useful, and losing it
           -- would make the consent state look like a gap in the record.
           case
             when v_text_allowed or not (coalesce(i.payload, '{}'::jsonb) ? 'text')
               then coalesce(i.payload, '{}'::jsonb)
             else coalesce(i.payload, '{}'::jsonb) - 'text'
           end,
           now() + interval '72 hours'
    from incoming i
    where i.event_id is not null
      and i.event_type is not null
      and i.observed_at is not null
      and coalesce(i.schema_version, 1) between 1 and 3
      and i.observed_at > now() - interval '30 days'
      and i.observed_at < now() + interval '5 minutes'
    on conflict (device_id, event_id) do nothing
    returning 1
  )
  select count(*) into v_accepted from inserted;

  update public.devices set last_seen_at = now() where id = v_device;

  return jsonb_build_object(
    'accepted', v_accepted,
    'rejected', greatest(v_count - v_accepted, 0),
    'notification_text_allowed', v_text_allowed
  );
end;
$$;

revoke all on function public.rpc_ingest_events_v1(jsonb) from public, anon;
grant execute on function public.rpc_ingest_events_v1(jsonb) to authenticated;
