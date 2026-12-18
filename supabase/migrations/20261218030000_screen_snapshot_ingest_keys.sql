-- SS-06 — accept both snapshot envelope keys emitted by screen-text clients.
--
-- Renamed from 20261216110000_screen_snapshot_ingest_keys.sql: that version is
-- shared with call_log_rpc.sql, and Supabase's schema_migrations.version primary
-- key cannot record both. The body is idempotent create-or-replace/revoke, so
-- re-applying it under this later version is safe on databases that already ran
-- the old file.
--
-- Older clients use `snapshot`; the Android collector uses `screen_snapshot`.
-- Keep one canonical derived object in screen_snapshots and never retain either
-- inline key in device_events.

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
  v_screen_text_allowed boolean;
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

  select c.enabled into v_text_allowed
  from public.permission_consents c
  where c.device_id = p_device and c.category = 'notification_text'
  order by c.created_at desc limit 1;
  v_text_allowed := coalesce(v_text_allowed, false);

  select c.enabled into v_screen_text_allowed
  from public.permission_consents c
  where c.device_id = p_device and c.category = 'screen_text'
  order by c.created_at desc limit 1;
  v_screen_text_allowed := coalesce(v_screen_text_allowed, false);

  select c.enabled into v_location_allowed
  from public.permission_consents c
  where c.device_id = p_device and c.category = 'location_precise'
  order by c.created_at desc limit 1;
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
            and v_screen_text_allowed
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
  exception when others then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'event batch contains an invalid typed field';
  end;
end;
$$;

revoke all on function public.ingest_events_for_device(uuid, jsonb)
  from public, anon, authenticated;
