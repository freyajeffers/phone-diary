-- Sneakernet import (§16, W07-01).
--
-- A phone with no signal still records; what it cannot do is tell anyone. Its queue can be
-- carried out as an encrypted bundle and uploaded by a parent who does have a connection,
-- and this is where that bundle lands.
--
-- The rules the phone's own upload obeys are the rules here, because they are the same
-- function: consent-gated screen text, coarsened location, capture blocks, the retention
-- window, the hourly budget, the 30-day floor. Anything weaker would make the file path
-- the way to get around a limit the network path enforces.
--
-- Which means the ingest core has to become device-parameterised. It was written against
-- `current_device_id()`, which only a device's own session can answer; a parent's session
-- cannot. The body moves into `ingest_events_for_device()` and `rpc_ingest_events_v1()`
-- becomes a thin wrapper around it, so there is still exactly one implementation.

-- 1. The core, with the device as an argument.
--
-- SECURITY DEFINER like its callers, and not executable by any client role: it takes the
-- device id on trust, so it must never be reachable from a session that could choose one.
create or replace function public.ingest_events_for_device(
  p_device uuid,
  p_batch jsonb
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_count int;
  v_accepted int;
  v_blocked int;
  v_recent int;
  v_hourly int;
  v_text_allowed boolean;
  v_location_allowed boolean;
  v_retention_days int;
begin
  if p_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_batch) is distinct from 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'batch must be an array';
  end if;

  v_count := jsonb_array_length(p_batch);
  if v_count = 0 then
    return jsonb_build_object('accepted', 0, 'rejected', 0, 'blocked', 0);
  end if;
  if v_count > 500 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'max 500 events per batch';
  end if;

  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  -- §19.4 flood quota. Configured rather than hard-coded so a test can prove the refusal
  -- with three rows instead of two thousand, and clamped so a bad setting cannot open the
  -- door or lock the phone out entirely.
  v_hourly := coalesce(nullif(current_setting('app.hourly_event_budget', true), '')::int, 2000);
  v_hourly := greatest(1, least(v_hourly, 100000));

  select count(*) into v_recent
  from public.device_events
  where device_id = p_device
    and received_at > now() - interval '1 hour';

  if v_recent + v_count > v_hourly then
    raise exception using errcode = 'PT429', message = 'RATE_LIMITED',
      detail = format(
        'hourly event budget of %s would be exceeded (%s already received this hour, %s in this batch)',
        v_hourly, v_recent, v_count);
  end if;

  select c.enabled into v_text_allowed
  from public.permission_consents c
  where c.device_id = p_device and c.category = 'notification_text'
  order by c.created_at desc limit 1;
  v_text_allowed := coalesce(v_text_allowed, false);

  select c.enabled into v_location_allowed
  from public.permission_consents c
  where c.device_id = p_device and c.category = 'location_precise'
  order by c.created_at desc limit 1;
  v_location_allowed := coalesce(v_location_allowed, false);

  v_retention_days := coalesce(
    (select default_days from public.retention_settings where device_id = p_device), 7);

  -- Counted separately: "rejected" means malformed, "blocked" means the parent
  -- asked for it, and conflating them would hide a working rule in a bug number.
  select count(*) into v_blocked
  from jsonb_to_recordset(p_batch) as x(payload jsonb)
  where exists (
    select 1 from public.app_capture_blocks b
    where b.device_id = p_device
      and b.package_name = coalesce(
            x.payload ->> 'package_name', x.payload ->> 'package'));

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
  ), sanitized as (
    select i.*,
           case
             when v_text_allowed or not (coalesce(i.payload, '{}'::jsonb) ? 'text')
               then coalesce(i.payload, '{}'::jsonb)
             else coalesce(i.payload, '{}'::jsonb) - 'text'
           end as p1
    from incoming i
  ), located as (
    select s.*,
           case
             when s.p1 ? 'latitude' and s.p1 ? 'longitude'
               then case
                      when v_location_allowed then
                        s.p1 || jsonb_build_object('precision', 'exact')
                      else
                        s.p1
                          || jsonb_build_object(
                               'latitude', round((s.p1 ->> 'latitude')::numeric, 2),
                               'longitude', round((s.p1 ->> 'longitude')::numeric, 2),
                               'precision', 'coarse')
                    end
             else s.p1
           end as final_payload
    from sanitized s
  ), valid as (
    select l.*,
           exists (
             select 1
             from public.app_capture_blocks b
             where b.device_id = p_device
               and b.package_name = coalesce(
                     l.final_payload ->> 'package_name',
                     l.final_payload ->> 'package')
           ) as is_blocked
    from located l
    where l.event_id is not null
      and l.event_type is not null
      and l.observed_at is not null
      and coalesce(l.schema_version, 1) between 1 and 3
      and l.observed_at > now() - interval '30 days'
      and l.observed_at < now() + interval '5 minutes'
  ), inserted as (
    insert into public.device_events (
      family_id, device_id, event_id, event_type, schema_version,
      observed_at, recorded_at, timezone, status, source,
      consent_category, consent_version, policy_revision, payload,
      retention_expires_at
    )
    select v_family, p_device, l.event_id, l.event_type, coalesce(l.schema_version, 1),
           l.observed_at, coalesce(l.recorded_at, l.observed_at), l.timezone,
           coalesce(l.status, 'observed'), coalesce(l.source, 'device'),
           l.consent_category, l.consent_version, l.policy_revision,
           l.final_payload,
           -- The parent's choice. A blocked app is dropped here rather than
           -- stored and filtered on read: content never written cannot leak
           -- through an export, a backup, or a support request.
           l.observed_at + make_interval(days => v_retention_days)
    from valid l
    where not l.is_blocked
    on conflict (device_id, event_id) do nothing
    returning 1
  )
  select count(*) into v_accepted from inserted;

  update public.devices set last_seen_at = now() where id = p_device;

  return jsonb_build_object(
    'accepted', v_accepted,
    'rejected', greatest(v_count - v_accepted - v_blocked, 0),
    'blocked', v_blocked,
    'notification_text_allowed', v_text_allowed,
    'location_precise_allowed', v_location_allowed,
    'retention_days', v_retention_days
  );
end;
$$;

revoke all on function public.ingest_events_for_device(uuid, jsonb) from public, anon, authenticated;

-- 2. The device's own upload, unchanged in behaviour and now a wrapper.
create or replace function public.rpc_ingest_events_v1(p_batch jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  return public.ingest_events_for_device(v_device, p_batch);
end;
$$;

revoke all on function public.rpc_ingest_events_v1(jsonb) from public, anon;
grant execute on function public.rpc_ingest_events_v1(jsonb) to authenticated;

-- 3. A parent's import of a bundle carried off an offline phone.
--
-- The bundle names the device, but the name is not the authorization: the caller must be
-- an active member of the family that owns that device, and the device must belong to it.
-- A refused device is refused the same way a missing one is, so the function cannot be
-- used to discover which device ids exist.
create or replace function public.rpc_import_sneakernet_events_v1(
  p_device uuid,
  p_batch jsonb
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
begin
  if (select auth.uid()) is null then
    raise exception using errcode = 'PT401', message = 'UNAUTHENTICATED';
  end if;

  select d.family_id into v_family from public.devices d where d.id = p_device;
  if v_family is null or not public.is_family_member(v_family) then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  return public.ingest_events_for_device(p_device, p_batch);
end;
$$;

revoke all on function public.rpc_import_sneakernet_events_v1(uuid, jsonb) from public, anon;
grant execute on function public.rpc_import_sneakernet_events_v1(uuid, jsonb) to authenticated;

comment on function public.rpc_import_sneakernet_events_v1(uuid, jsonb) is
  'Parent-side ingest of an encrypted sneakernet bundle: same consent, block, retention and budget rules as the device''s own upload.';

-- 4. The policy a parent can carry out to an offline phone.
--
-- The canonical text is `body::text`, computed here rather than in JavaScript, because
-- that is the exact string the device hashes and verifies: a bundle built from
-- `JSON.stringify(body)` would differ in spacing and key order, and every offline policy
-- would fail to verify for a reason nobody could see. One source for the signed bytes.
create or replace function public.rpc_sneakernet_policy_v1(p_device uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  r record;
begin
  if (select auth.uid()) is null then
    raise exception using errcode = 'PT401', message = 'UNAUTHENTICATED';
  end if;

  select d.family_id into v_family from public.devices d where d.id = p_device;
  if v_family is null or not public.is_family_member(v_family) then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  select pr.revision, pr.body::text as canonical, pr.body_sha256,
         pr.signing_key_id, sk.public_key_pem, pr.envelope
    into r
  from public.policy_revisions pr
  left join public.signing_keys sk on sk.key_id = pr.signing_key_id
  where pr.device_id = p_device
  order by pr.revision desc
  limit 1;

  if not found then
    return jsonb_build_object('revision', 0);
  end if;

  return jsonb_build_object(
    'revision', r.revision,
    'canonical', r.canonical,
    'sha256', r.body_sha256,
    'key_id', r.signing_key_id,
    'signing_key', r.public_key_pem,
    'signature', r.envelope ->> 'signature'
  );
end;
$$;

revoke all on function public.rpc_sneakernet_policy_v1(uuid) from public, anon;
grant execute on function public.rpc_sneakernet_policy_v1(uuid) to authenticated;

comment on function public.rpc_sneakernet_policy_v1(uuid) is
  'The latest signed policy for one device, as the exact bytes a phone verifies — the source of a sneakernet policy bundle.';
