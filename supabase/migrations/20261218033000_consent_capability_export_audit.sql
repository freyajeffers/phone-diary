-- Consent/capability backstop for content-sensitive events and the device export audit.
--
-- Two gaps closed here:
--   * The ingest/trigger redaction decision trusted the consent row alone. A child
--     could keep a policy that allows collection while the OS permission is denied
--     (accessibility for screen text, notification access for notification text), and
--     SMS_MESSAGE was not mapped to the sms_text consent at all, so a body could be
--     stored when notification_text was on but sms_text was off.
--   * rpc_export_device_events_v1 returned the phone's own events without an audit
--     entry, unlike the parent-facing rpc_read_export_v1.
--
-- The redaction decision lives in one helper so the BEFORE INSERT trigger (direct
-- inserts) and the ingest path (batch path) cannot drift. Capability is consulted
-- only when the device has reported it; a missing row falls back to consent so
-- older devices that do not report SMS are not broken. A granted-but-stale
-- capability (>24h) or a non-granted state strips content.

create or replace function public.pd_content_should_strip(
  p_device uuid,
  p_event_type text,
  p_payload jsonb,
  p_consent_category text default null
)
returns boolean
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_category text;
  v_granted boolean;
  v_capability text;
  v_state text;
  v_checked_at timestamptz;
begin
  if p_device is null or p_payload is null then
    return false;
  end if;

  v_category := case
    when p_event_type = 'SCREEN_TEXT' then 'screen_text'
    when p_event_type = 'NOTIFICATION_POSTED'
      and (p_payload ?| array['title', 'text', 'big_text', 'sub_text'])
      then 'notification_text'
    when p_event_type in ('SMS_MESSAGE', 'SMS_METADATA')
      and (p_payload ?| array['text', 'body'])
      then 'sms_text'
    else p_consent_category
  end;

  if v_category is null
     or v_category not in ('notification_text', 'screen_text', 'sms_text') then
    return false;
  end if;

  select c.enabled into v_granted
  from public.permission_consents c
  where c.device_id = p_device
    and c.category = v_category
  order by c.created_at desc, c.id desc
  limit 1;

  if not coalesce(v_granted, false) then
    return true;
  end if;

  v_capability := case v_category
    when 'screen_text' then 'accessibility'
    when 'notification_text' then 'notification_access'
    when 'sms_text' then 'sms'
  end;

  if v_capability is not null then
    select c.state, c.checked_at into v_state, v_checked_at
    from public.device_capabilities c
    where c.device_id = p_device
      and c.capability = v_capability
    order by c.checked_at desc
    limit 1;

    if v_state is not null then
      -- The consent gate requires a fresh grant; ingest must not retain content
      -- on a stale or denied OS permission.
      if v_state <> 'granted'
         or v_checked_at < now() - interval '24 hours' then
        return true;
      end if;
    end if;
  end if;

  return false;
end;
$$;

revoke all on function public.pd_content_should_strip(uuid, text, jsonb, text)
  from public, anon, authenticated;

comment on function public.pd_content_should_strip(uuid, text, jsonb, text) is
  'True when content for a sensitive event category must be redacted: consent off, '
  'or a reported capability that is not granted within 24h. Missing capability rows '
  'fall back to consent.';

create or replace function public.device_events_enforce_consent()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  if public.pd_content_should_strip(
       new.device_id, new.event_type, new.payload, new.consent_category) then
    new.payload := coalesce(new.payload, '{}'::jsonb)
      - 'title' - 'text' - 'big_text' - 'sub_text'
      - 'screen_text' - 'snapshot' - 'screen_snapshot'
      - 'snapshot_json' - 'has_snapshot' - 'body';
  end if;
  return new;
end;
$$;

-- The trigger already exists; replacing the function is the forward-only fix.
-- Keep the existing grant/revoke surface on the trigger function.
revoke all on function public.device_events_enforce_consent() from public, anon, authenticated;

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
  v_skew interval;
  v_skew_ahead int := 0;
  v_skew_behind int := 0;
  v_skew_worst int := 0;
  v_received_at timestamptz := now();
begin
  if p_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_batch) is distinct from 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'batch must be an array';
  end if;

  v_family := public.pd_require_active_device(p_device, true);

  v_count := jsonb_array_length(p_batch);
  if v_count = 0 then
    return jsonb_build_object('accepted', 0, 'rejected', 0, 'blocked', 0);
  end if;
  if v_count > 500 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'max 500 events per batch';
  end if;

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

  -- Kept for the response's compatibility with older clients; the redaction
  -- decision itself is per-event and capability-aware below.
  select c.enabled into v_text_allowed
  from public.permission_consents c
  where c.device_id = p_device and c.category = 'notification_text'
  order by c.created_at desc, c.id desc
  limit 1;
  v_text_allowed := coalesce(v_text_allowed, false);

  select c.enabled into v_location_allowed
  from public.permission_consents c
  where c.device_id = p_device and c.category = 'location_precise'
  order by c.created_at desc, c.id desc
  limit 1;
  v_location_allowed := coalesce(v_location_allowed, false);

  v_retention_days := coalesce(
    (select default_days from public.retention_settings where device_id = p_device), 7);

  v_skew := make_interval(secs => greatest(1, least(
    coalesce(nullif(current_setting('app.clock_skew_budget_seconds', true), '')::int, 7200),
    604800)));

  begin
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
             when public.pd_content_should_strip(
                    p_device, i.event_type, i.payload, i.consent_category)
               then coalesce(i.payload, '{}'::jsonb)
                    - 'title' - 'text' - 'big_text' - 'sub_text'
                    - 'screen_text' - 'snapshot' - 'screen_snapshot'
                    - 'snapshot_json' - 'has_snapshot' - 'body'
             else coalesce(i.payload, '{}'::jsonb)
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
  ), with_snapshots as (
    select l.*,
           coalesce(l.final_payload -> 'snapshot',
                    l.final_payload -> 'screen_snapshot') as snapshot_payload
    from located l
  ), valid as (
    select l.*,
           exists (
             select 1
             from public.app_capture_blocks b
             where b.device_id = p_device
               and b.package_name = coalesce(
                     l.final_payload ->> 'package_name',
                     l.final_payload ->> 'package')
           ) as is_blocked,
           (l.event_type = 'SCREEN_TEXT'
            and l.snapshot_payload is not null
            and not public.pd_content_should_strip(
                  p_device, l.event_type, l.final_payload, l.consent_category)
            and jsonb_typeof(l.snapshot_payload) = 'object'
            and l.snapshot_payload ->> 'v' = 'pd.screen_snapshot.v1'
            and octet_length(l.snapshot_payload::text) <= 32768) as snapshot_ok
    from with_snapshots l
    where l.event_id is not null
      and l.event_type is not null
      and l.observed_at is not null
      and coalesce(l.schema_version, 1) between 1 and 3
      and l.observed_at > now() - interval '30 days'
      and l.observed_at < now() + interval '5 minutes'
  ), prepared as (
    select v.*,
           case when v.snapshot_ok and not v.is_blocked
             then (v.final_payload - 'snapshot' - 'screen_snapshot' - 'has_snapshot')
                    || jsonb_build_object('has_snapshot', true)
             else v.final_payload - 'snapshot' - 'screen_snapshot' - 'has_snapshot'
           end as event_payload
    from valid v
  ), snapshot_upserts as (
    insert into public.screen_snapshots (
      family_id, device_id, event_id, observed_at, received_at, snapshot, expires_at
    )
    select v_family, p_device, l.event_id, l.observed_at, v_received_at,
           l.snapshot_payload,
           least(v_received_at + interval '72 hours',
                 v_received_at + make_interval(days => v_retention_days))
    from prepared l
    where l.snapshot_ok and not l.is_blocked
    on conflict (device_id, event_id) do update
      set family_id = excluded.family_id,
          observed_at = excluded.observed_at,
          received_at = excluded.received_at,
          snapshot = excluded.snapshot,
          expires_at = excluded.expires_at
    returning 1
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
           l.event_payload,
           v_received_at + make_interval(days => v_retention_days)
    from prepared l
    where not l.is_blocked
    on conflict (device_id, event_id) do nothing
    returning 1
  )
  select count(*) into v_accepted from inserted;

  with skewed as (
    select count(*) filter (where s.observed_at > now() + v_skew) as ahead,
           count(*) filter (where s.observed_at < now() - v_skew) as behind,
           coalesce(max(abs(extract(epoch from (s.observed_at - now())))::int), 0) as worst
    from jsonb_to_recordset(p_batch) as s(observed_at timestamptz)
    where s.observed_at is not null
  )
  select ahead, behind, worst into v_skew_ahead, v_skew_behind, v_skew_worst
  from skewed;

  update public.devices set last_seen_at = now() where id = p_device;

  return jsonb_build_object(
    'accepted', v_accepted,
    'rejected', greatest(v_count - v_accepted - v_blocked, 0),
    'blocked', v_blocked,
    'notification_text_allowed', v_text_allowed,
    'location_precise_allowed', v_location_allowed,
    'retention_days', v_retention_days,
    'clock_skew', jsonb_build_object(
      'ahead', coalesce(v_skew_ahead, 0),
      'behind', coalesce(v_skew_behind, 0),
      'budget_seconds', extract(epoch from v_skew)::int)
  );
end;
$$;

revoke all on function public.ingest_events_for_device(uuid, jsonb)
  from public, anon, authenticated;

comment on function public.ingest_events_for_device(uuid, jsonb) is
  'Ingest one device batch with capability-aware consent redaction. Content is '
  'stripped when the matching consent is off or a reported capability is not '
  'freshly granted; missing capability rows fall back to consent.';

-- Device-side export audit. The export is authorised as the device, so it cannot
-- use pd_audit_sensitive_read (owner/parent only). This records the same
-- READ_SENSITIVE_DATA category with the device as actor, preserving the chain.
create or replace function public.pd_audit_device_export(
  p_family uuid,
  p_device uuid,
  p_rows integer
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_entry text;
begin
  if p_family is null or p_device is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  if not exists (
    select 1 from public.devices d
    where d.id = p_device and d.family_id = p_family
  ) then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  v_entry := public.append_audit(
    p_family, 'device', p_device, 'READ_SENSITIVE_DATA', 'device', p_device,
    jsonb_build_object('category', 'export', 'rows', p_rows));

  return jsonb_build_object(
    'entry', v_entry,
    'detail', jsonb_build_object('category', 'export', 'rows', p_rows));
end;
$$;

revoke all on function public.pd_audit_device_export(uuid, uuid, integer)
  from public, anon, authenticated;

comment on function public.pd_audit_device_export(uuid, uuid, integer) is
  'Append a READ_SENSITIVE_DATA export entry for the device itself, where the '
  'owner/parent-only audit helper cannot be used.';

create or replace function public.rpc_export_device_events_v1(
  p_from timestamptz default now() - interval '7 days',
  p_to timestamptz default now(),
  p_limit integer default 5000)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_rows jsonb;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'this export is for the phone itself; a parent uses /f/…/export';
  end if;

  select d.family_id into v_family
  from public.devices d
  where d.id = v_device;

  if v_family is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if p_to <= p_from then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'the window ends before it starts';
  end if;

  if p_limit not between 1 and 10000 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'limit must be between 1 and 10000';
  end if;

  select coalesce(jsonb_agg(row_to_json(t) order by t.observed_at), '[]'::jsonb)
    into v_rows
  from (
    select e.event_id,
           e.event_type,
           e.observed_at,
           e.recorded_at,
           e.status,
           e.consent_category,
           e.payload ->> 'package_name' as package,
           e.payload ->> 'label' as label,
           e.payload ->> 'title' as title,
           coalesce(e.payload ->> 'text', e.payload ->> 'screen_text') as text,
           e.payload ->> 'latitude' as latitude,
           e.payload ->> 'longitude' as longitude,
           e.payload ->> 'precision' as precision
    from public.device_events e
    where e.device_id = v_device
      and e.observed_at >= p_from
      and e.observed_at < p_to
    order by e.observed_at
    limit p_limit
  ) t;

  perform public.pd_audit_device_export(v_family, v_device, jsonb_array_length(v_rows));

  return jsonb_build_object(
    'device_id', v_device,
    'from', p_from,
    'to', p_to,
    'limit', p_limit,
    'count', jsonb_array_length(v_rows),
    'rows', v_rows);
  exception when others then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'event batch contains an invalid typed field';
  end;
end;
$function$;

comment on function public.rpc_export_device_events_v1(timestamptz, timestamptz, integer) is
  'The phone''s own events, for the child''s copy of their diary. Scoped by '
  'current_device_id(): a parent token gets PT403 rather than another family''s rows. '
  'Writes one device-actor READ_SENSITIVE_DATA/export audit entry.';

grant execute on function public.rpc_export_device_events_v1(timestamptz, timestamptz, integer)
  to authenticated;
