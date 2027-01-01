-- Configurable TTLs for structural screen snapshots and low-res WebP screenshots.
--
-- Screenshot retention defaults to 72 hours and is hard-capped at 72 hours (1..72h).
-- Structural snapshot retention defaults to 72 hours and is configurable (1..720h),
-- always bounded by the device's overall diary retention window.
-- All SECURITY DEFINER functions pin `search_path = pg_catalog, public`.

alter table public.retention_settings
  add column if not exists snapshot_ttl_hours int not null default 72,
  add column if not exists screenshot_ttl_hours int not null default 72;

do $$
begin
  if not exists (
    select 1 from pg_constraint where conname = 'retention_settings_snapshot_ttl_bounds'
  ) then
    alter table public.retention_settings
      add constraint retention_settings_snapshot_ttl_bounds
      check (snapshot_ttl_hours between 1 and 720);
  end if;

  if not exists (
    select 1 from pg_constraint where conname = 'retention_settings_screenshot_ttl_bounds'
  ) then
    alter table public.retention_settings
      add constraint retention_settings_screenshot_ttl_bounds
      check (screenshot_ttl_hours between 1 and 72);
  end if;
end
$$;

alter table public.screen_snapshots
  add column if not exists screenshot_expires_at timestamptz;

-- Allow configurable snapshot_ttl_hours up to 720 hours (30 days).
alter table public.screen_snapshots
  drop constraint if exists screen_snapshots_expiry;
alter table public.screen_snapshots
  add constraint screen_snapshots_expiry
  check (expires_at <= received_at + interval '30 days');

-- Short-lived audited read tickets minted exclusively by rpc_read_screen_snapshot_v1
-- after pd_audit_sensitive_read succeeds, preventing direct unaudited Storage downloads.
create table if not exists public.screen_screenshot_read_tickets (
  user_id uuid not null,
  object_path text not null,
  expires_at timestamptz not null,
  primary key (user_id, object_path)
);

alter table public.screen_screenshot_read_tickets enable row level security;
revoke all on table public.screen_screenshot_read_tickets from public, anon, authenticated;

create or replace function public.can_read_screen_screenshot_object(p_object_name text)
returns boolean
language plpgsql
stable
security definer
set search_path = pg_catalog, public
as $$
declare
  v_op text := nullif(current_setting('storage.operation', true), '');
  v_uid uuid := auth.uid();
  v_family uuid;
  v_device uuid;
begin
  -- Restrict SELECT to authenticated downloads only so short-lived read tickets
  -- cannot authorize signed-URL creation (which bypasses RLS on download) or listing.
  if v_op is null
     or v_op not in (
       'storage.object.get_authenticated',
       'storage.object.get_authenticated_info',
       'object.get_authenticated',
       'object.get_authenticated_info'
     ) then
    return false;
  end if;

  if v_uid is null
     or p_object_name is null
     or p_object_name !~ '^[0-9a-f-]{36}/[0-9a-f-]{36}/[0-9a-f-]{36}\.webp$' then
    return false;
  end if;

  v_family := split_part(p_object_name, '/', 1)::uuid;
  v_device := split_part(p_object_name, '/', 2)::uuid;

  if not (
    exists (
      select 1
      from public.family_memberships fm
      where fm.user_id = v_uid
        and fm.role in ('owner', 'parent')
        and fm.family_id = v_family
    )
    or exists (
      select 1
      from public.devices d
      where d.id = public.current_device_id()
        and d.revoked_at is null
        and d.id = v_device
        and d.family_id = v_family
    )
  ) then
    return false;
  end if;

  if not exists (
    select 1
    from public.screen_screenshot_read_tickets t
    where t.user_id = v_uid
      and t.object_path = p_object_name
      and t.expires_at > now()
  ) then
    return false;
  end if;

  return exists (
    select 1
    from public.screen_snapshots s
    where s.screenshot_path = p_object_name
      and s.family_id = v_family
      and s.device_id = v_device
      and s.expires_at > now()
      and coalesce(s.screenshot_expires_at, s.expires_at) > now()
      and coalesce((
        select c.enabled
        from public.permission_consents c
        where c.device_id = s.device_id
          and c.category = 'screen_text'
        order by c.created_at desc
        limit 1
      ), false)
  );
end;
$$;

revoke all on function public.can_read_screen_screenshot_object(text) from public, anon, authenticated;
grant execute on function public.can_read_screen_screenshot_object(text) to authenticated;

-- Tighten Storage SELECT policy to also enforce screenshot_expires_at and current consent.
do $$
begin
  if to_regclass('storage.objects') is not null then
    begin
      drop policy if exists screen_screenshots_family_select on storage.objects;
      create policy screen_screenshots_family_select
        on storage.objects
        for select
        to authenticated
        using (
          bucket_id = 'screen-screenshots'
          and public.can_read_screen_screenshot_object(name)
        );
    exception when insufficient_privilege then
      null;
    end;
  end if;
end
$$;

create or replace function public.rpc_capture_policy_v1(p_device uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = pg_catalog, public
as $$
declare
  v_family uuid;
  v_days int;
  v_snapshot_ttl_hours int;
  v_screenshot_ttl_hours int;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent', 'child']);

  select default_days, snapshot_ttl_hours, screenshot_ttl_hours
    into v_days, v_snapshot_ttl_hours, v_screenshot_ttl_hours
  from public.retention_settings where device_id = p_device;

  return jsonb_build_object(
    'retention_days', coalesce(v_days, 7),
    'snapshot_ttl_hours', coalesce(v_snapshot_ttl_hours, 72),
    'screenshot_ttl_hours', coalesce(v_screenshot_ttl_hours, 72),
    'blocked', coalesce((
      select jsonb_agg(package_name order by package_name)
      from public.app_capture_blocks where device_id = p_device), '[]'::jsonb),
    'retained_events', coalesce((
      select count(*)
      from public.device_events e
      where e.device_id = p_device
        and exists (
          select 1 from public.app_capture_blocks b
          where b.device_id = p_device
            and b.package_name = coalesce(e.payload ->> 'package_name', e.payload ->> 'package'))), 0)
  );
end;
$$;

revoke all on function public.rpc_capture_policy_v1(uuid) from public, anon, authenticated;
grant execute on function public.rpc_capture_policy_v1(uuid) to authenticated;

drop function if exists public.rpc_set_retention_v1(uuid, int);
drop function if exists public.rpc_set_retention_v1(uuid, int, int, int);

create or replace function public.rpc_set_retention_v1(
  p_device uuid,
  p_days int,
  p_snapshot_ttl_hours int default null,
  p_screenshot_ttl_hours int default null
)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  v_family uuid;
  v_snapshot_hours int;
  v_screenshot_hours int;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  perform public.pd_require_two_of_two(v_family, 'set_retention', null, p_device);

  if p_days is null or p_days < 1 or p_days > 90 then
    raise exception using errcode = 'PT422', message = 'VALIDATION_FAILED',
      detail = 'retention must be between 1 and 90 days';
  end if;

  if p_snapshot_ttl_hours is not null and (p_snapshot_ttl_hours < 1 or p_snapshot_ttl_hours > 720) then
    raise exception using errcode = 'PT422', message = 'VALIDATION_FAILED',
      detail = 'snapshot TTL must be between 1 and 720 hours';
  end if;

  if p_screenshot_ttl_hours is not null and (p_screenshot_ttl_hours < 1 or p_screenshot_ttl_hours > 72) then
    raise exception using errcode = 'PT422', message = 'VALIDATION_FAILED',
      detail = 'screenshot TTL must be between 1 and 72 hours';
  end if;

  select coalesce(p_snapshot_ttl_hours, r.snapshot_ttl_hours, 72),
         coalesce(p_screenshot_ttl_hours, r.screenshot_ttl_hours, 72)
    into v_snapshot_hours, v_screenshot_hours
  from (select 1) s
  left join public.retention_settings r on r.device_id = p_device;

  insert into public.retention_settings as r (
    device_id, default_days, snapshot_ttl_hours, screenshot_ttl_hours, updated_by, updated_at
  )
  values (p_device, p_days, v_snapshot_hours, v_screenshot_hours, auth.uid(), now())
  on conflict (device_id) do update
    set default_days = excluded.default_days,
        snapshot_ttl_hours = excluded.snapshot_ttl_hours,
        screenshot_ttl_hours = excluded.screenshot_ttl_hours,
        updated_by = excluded.updated_by,
        updated_at = now();

  return jsonb_build_object(
    'days', p_days,
    'snapshot_ttl_hours', v_snapshot_hours,
    'screenshot_ttl_hours', v_screenshot_hours
  );
end;
$$;

revoke all on function public.rpc_set_retention_v1(uuid, int, int, int) from public, anon, authenticated;
grant execute on function public.rpc_set_retention_v1(uuid, int, int, int) to authenticated;

-- Only serve screenshot metadata while the screenshot TTL has not elapsed.
create or replace function public.pd_screen_snapshot_json_v1(
  p_device uuid,
  p_event uuid
)
returns jsonb
language plpgsql
stable
security definer
set search_path = pg_catalog, public
as $function$
declare
  v_result jsonb;
  v_allowed boolean;
begin
  select coalesce(c.enabled, false)
    into v_allowed
  from public.permission_consents c
  where c.device_id = p_device
    and c.category = 'screen_text'
  order by c.created_at desc
  limit 1;

  if not coalesce(v_allowed, false) then
    return null;
  end if;

  select jsonb_build_object(
           'event_id', e.event_id,
           'observed_at', e.observed_at,
           'expires_at', s.expires_at,
           'package', coalesce(e.payload ->> 'package_name', e.payload ->> 'package'),
           'label', e.payload ->> 'label',
           'screen_text', left(coalesce(e.payload ->> 'screen_text', e.payload ->> 'text', ''), 2048),
           'truncated', case
             when e.payload ->> 'truncated' in ('true', 'false')
               then (e.payload ->> 'truncated')::boolean
             else false
           end,
           'snapshot', s.snapshot)
         || case
              when s.screenshot_path is not null
               and coalesce(s.screenshot_expires_at, s.expires_at) > now()
              then jsonb_build_object(
                'screenshot_path', s.screenshot_path,
                'screenshot_width', s.screenshot_width,
                'screenshot_height', s.screenshot_height,
                'screenshot_sha256', s.screenshot_sha256,
                'screenshot_expires_at', coalesce(s.screenshot_expires_at, s.expires_at)
              )
              else '{}'::jsonb
            end
    into v_result
  from public.all_device_events e
  join public.screen_snapshots s
    on s.device_id = e.device_id
   and s.event_id = e.event_id
   and s.family_id = e.family_id
   and s.observed_at = e.observed_at
  where e.device_id = p_device
    and e.event_id = p_event
    and e.event_type = 'SCREEN_TEXT'
    and s.expires_at > now();

  return v_result;
end;
$function$;

revoke all on function public.pd_screen_snapshot_json_v1(uuid, uuid)
  from public, anon, authenticated;

-- Mint a short-lived Storage read ticket only after pd_audit_sensitive_read succeeds.
create or replace function public.rpc_read_screen_snapshot_v1(
  p_device uuid,
  p_event uuid
)
returns jsonb
language plpgsql
volatile
security definer
set search_path = pg_catalog, public
as $function$
declare
  v_family uuid;
  v_result jsonb;
begin
  select d.family_id into v_family
  from public.devices d
  where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  v_result := public.pd_screen_snapshot_json_v1(p_device, p_event);
  if v_result is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  -- Audit before returning the sensitive body or minting a Storage read ticket.
  perform public.pd_audit_sensitive_read(v_family, p_device, 'diary', 1, null);

  if v_result ? 'screenshot_path' and auth.uid() is not null then
    insert into public.screen_screenshot_read_tickets (user_id, object_path, expires_at)
    values (auth.uid(), v_result ->> 'screenshot_path', now() + interval '60 seconds')
    on conflict (user_id, object_path) do update
      set expires_at = greatest(public.screen_screenshot_read_tickets.expires_at, excluded.expires_at);
  end if;

  return v_result;
end;
$function$;

revoke all on function public.rpc_read_screen_snapshot_v1(uuid, uuid)
  from public, anon, authenticated;
grant execute on function public.rpc_read_screen_snapshot_v1(uuid, uuid) to authenticated;

-- Apply configured snapshot_ttl_hours and screenshot_ttl_hours (max 72h) on ingest.
create or replace function public.ingest_events_for_device(
  p_device uuid,
  p_batch jsonb
)
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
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
  v_snapshot_ttl_hours int;
  v_screenshot_ttl_hours int;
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

  select c.enabled into v_location_allowed
  from public.permission_consents c
  where c.device_id = p_device and c.category = 'location_precise'
  order by c.created_at desc limit 1;
  v_location_allowed := coalesce(v_location_allowed, false);

  select coalesce(r.default_days, 7),
         greatest(1, least(coalesce(r.snapshot_ttl_hours, 72), 720)),
         greatest(1, least(coalesce(r.screenshot_ttl_hours, 72), 72))
    into v_retention_days, v_snapshot_ttl_hours, v_screenshot_ttl_hours
  from (select 1) s
  left join public.retention_settings r on r.device_id = p_device;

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
                      - 'snapshot_json' - 'has_snapshot' - 'body' - 'subject'
                      - 'screenshot_path' - 'screenshot_width' - 'screenshot_height'
                      - 'screenshot_sha256' - 'has_screenshot'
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
                      l.final_payload -> 'screen_snapshot') as snapshot_payload,
             case
               when l.event_type = 'SCREEN_TEXT'
                 and not public.pd_content_should_strip(
                       p_device, l.event_type, l.final_payload, l.consent_category)
                 and l.final_payload ->> 'screenshot_path' ~ '^[0-9a-f-]{36}/[0-9a-f-]{36}/[0-9a-f-]{36}\.webp$'
                 and l.final_payload ->> 'screenshot_path' like (v_family::text || '/' || p_device::text || '/%.webp')
                 then l.final_payload ->> 'screenshot_path'
               else null
             end as valid_screenshot_path,
             case
               when (l.final_payload ->> 'screenshot_width') ~ '^[0-9]+$'
                 and (l.final_payload ->> 'screenshot_width')::int between 1 and 2048
                 then (l.final_payload ->> 'screenshot_width')::int
               else null
             end as valid_screenshot_width,
             case
               when (l.final_payload ->> 'screenshot_height') ~ '^[0-9]+$'
                 and (l.final_payload ->> 'screenshot_height')::int between 1 and 4096
                 then (l.final_payload ->> 'screenshot_height')::int
               else null
             end as valid_screenshot_height,
             case
               when l.final_payload ->> 'screenshot_sha256' ~ '^[0-9a-f]{64}$'
                 then l.final_payload ->> 'screenshot_sha256'
               else null
             end as valid_screenshot_sha256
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
              and l.final_payload ?| array['snapshot', 'screen_snapshot']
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
             (v.final_payload
               - 'snapshot' - 'screen_snapshot' - 'has_snapshot'
               - 'screenshot_path' - 'screenshot_width' - 'screenshot_height'
               - 'screenshot_sha256' - 'has_screenshot')
             || case when v.snapshot_ok and not v.is_blocked
                  then jsonb_build_object('has_snapshot', true)
                  else '{}'::jsonb
                end
             || case when v.snapshot_ok and not v.is_blocked and v.valid_screenshot_path is not null
                  then jsonb_build_object('has_screenshot', true)
                  else '{}'::jsonb
                end as event_payload
      from valid v
    ), snapshot_upserts as (
      insert into public.screen_snapshots (
        family_id, device_id, event_id, observed_at, received_at, snapshot, expires_at,
        screenshot_path, screenshot_width, screenshot_height, screenshot_sha256,
        screenshot_expires_at
      )
      select v_family, p_device, l.event_id, l.observed_at, v_received_at,
             l.snapshot_payload,
             least(v_received_at + make_interval(hours => v_snapshot_ttl_hours),
                   v_received_at + make_interval(days => v_retention_days)),
             l.valid_screenshot_path,
             case when l.valid_screenshot_path is not null then l.valid_screenshot_width else null end,
             case when l.valid_screenshot_path is not null then l.valid_screenshot_height else null end,
             case when l.valid_screenshot_path is not null then l.valid_screenshot_sha256 else null end,
             case when l.valid_screenshot_path is not null
               then least(v_received_at + make_interval(hours => v_screenshot_ttl_hours),
                          v_received_at + make_interval(days => v_retention_days))
               else null
             end
      from prepared l
      where l.snapshot_ok and not l.is_blocked
      on conflict (device_id, event_id) do update
        set family_id = excluded.family_id,
            observed_at = excluded.observed_at,
            received_at = excluded.received_at,
            snapshot = excluded.snapshot,
            expires_at = excluded.expires_at,
            screenshot_path = coalesce(excluded.screenshot_path, public.screen_snapshots.screenshot_path),
            screenshot_width = coalesce(excluded.screenshot_width, public.screen_snapshots.screenshot_width),
            screenshot_height = coalesce(excluded.screenshot_height, public.screen_snapshots.screenshot_height),
            screenshot_sha256 = coalesce(excluded.screenshot_sha256, public.screen_snapshots.screenshot_sha256),
            screenshot_expires_at = coalesce(excluded.screenshot_expires_at, public.screen_snapshots.screenshot_expires_at)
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
      'snapshot_ttl_hours', v_snapshot_ttl_hours,
      'screenshot_ttl_hours', v_screenshot_ttl_hours,
      'clock_skew', jsonb_build_object(
        'ahead', coalesce(v_skew_ahead, 0),
        'behind', coalesce(v_skew_behind, 0),
        'budget_seconds', extract(epoch from v_skew)::int)
    );
  exception
    when others then
      if sqlstate ~ '^PT[0-9]+$' then
        raise;
      else
        raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
          detail = 'event batch contains an invalid typed field';
      end if;
  end;
end;
$$;

revoke all on function public.ingest_events_for_device(uuid, jsonb)
  from public, anon, authenticated;


-- Durable queue of expired and orphaned screenshot object paths awaiting Storage API deletion.
create table if not exists public.screen_screenshot_deletions (
  object_path text primary key,
  queued_at timestamptz not null default now(),
  attempts int not null default 0,
  last_attempted_at timestamptz
);

alter table public.screen_screenshot_deletions enable row level security;
revoke all on table public.screen_screenshot_deletions from public, anon, authenticated;

-- Host-worker RPCs for draining `public.screen_screenshot_deletions` without storing
-- a service-role key in Postgres Vault (KB-S0-1A3). Called on the 1-minute `pd-flush.timer`
-- cadence by the `notify-push` Edge Function, which already holds `SUPABASE_SERVICE_ROLE_KEY`.
create or replace function public.job_claim_screenshot_deletions_v1(
  p_limit integer default 200
)
returns text[]
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  v_limit integer := least(greatest(coalesce(p_limit, 200), 1), 500);
  v_paths text[];
begin
  -- Cancel queued orphan deletions if a matching unexpired snapshot has since arrived.
  delete from public.screen_screenshot_deletions d
  where exists (
    select 1
    from public.screen_snapshots s
    where s.screenshot_path = d.object_path
      and s.expires_at > now()
      and coalesce(s.screenshot_expires_at, s.expires_at) > now()
  );

  -- Prune rows whose Storage objects are already gone so the queue stays compact.
  if to_regclass('storage.objects') is not null then
    begin
      delete from public.screen_screenshot_deletions d
      where not exists (
        select 1
        from storage.objects o
        where o.bucket_id = 'screen-screenshots'
          and o.name = d.object_path
      );
    exception when insufficient_privilege then
      null;
    end;
  end if;

  with due as (
    select d.object_path
    from public.screen_screenshot_deletions d
    where (d.last_attempted_at is null
       or d.last_attempted_at < now() - interval '5 minutes')
      and not exists (
        select 1
        from public.screen_snapshots s
        where s.screenshot_path = d.object_path
          and s.expires_at > now()
          and coalesce(s.screenshot_expires_at, s.expires_at) > now()
      )
    order by d.queued_at asc
    limit v_limit
    for update skip locked
  ), claimed as (
    update public.screen_screenshot_deletions d
       set attempts = d.attempts + 1,
           last_attempted_at = now()
      from due
     where d.object_path = due.object_path
    returning d.object_path
  )
  select coalesce(array_agg(object_path), array[]::text[])
    into v_paths
  from claimed;

  return coalesce(v_paths, array[]::text[]);
end;
$$;

revoke all on function public.job_claim_screenshot_deletions_v1(integer) from public, anon, authenticated;
grant execute on function public.job_claim_screenshot_deletions_v1(integer) to service_role;

create or replace function public.job_complete_screenshot_deletions_v1(
  p_paths text[]
)
returns integer
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  v_deleted integer := 0;
begin
  if p_paths is null or coalesce(array_length(p_paths, 1), 0) = 0 then
    return 0;
  end if;

  delete from public.screen_screenshot_deletions
   where object_path = any(p_paths);
  get diagnostics v_deleted = row_count;
  return v_deleted;
end;
$$;

revoke all on function public.job_complete_screenshot_deletions_v1(text[]) from public, anon, authenticated;
grant execute on function public.job_complete_screenshot_deletions_v1(text[]) to service_role;

-- Extend job_retention_v1 to queue expired/orphaned Storage screenshot objects for the
-- host-triggered drain worker before discarding screen_snapshots metadata, and prune
-- expired read tickets.
create or replace function public.job_retention_v1()
returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
declare
  v_events int := 0;
  v_trimmed int := 0;
  v_commands int := 0;
  v_archived_commands int := 0;
  v_sessions int := 0;
  v_invites int := 0;
  v_retained_blocked int := 0;
  v_context int := 0;
  v_comms int := 0;
  v_alerts int := 0;
  v_decisions int := 0;
  v_screen_snapshots int := 0;
  v_screenshots_queued int := 0;
  v_screenshots_cleared int := 0;
  v_screenshots_pending int := 0;
begin
  v_events := coalesce((public.job_offload_expired_v1(50000)) ->> 'offloaded', '0')::int;
  v_trimmed := coalesce((public.job_offload_excess_v1(2000, 50000)) ->> 'offloaded', '0')::int;

  select count(*) into v_retained_blocked
  from public.device_events e
  where e.retention_expires_at <= now()
    and exists (
      select 1 from public.app_capture_blocks b
      where b.device_id = e.device_id
        and b.package_name = coalesce(e.payload ->> 'package_name', e.payload ->> 'package'));

  v_archived_commands := public.job_archive_commands_v1(7);
  v_commands := v_archived_commands;

  delete from public.enrollment_sessions
   where expires_at < now() - interval '1 day';
  get diagnostics v_sessions = row_count;

  delete from public.family_invites
   where expires_at < now() - interval '7 days';
  get diagnostics v_invites = row_count;

  delete from public.context_snapshots
   where expires_at <= now();
  get diagnostics v_context = row_count;

  delete from public.comms_metadata
   where expires_at <= now();
  get diagnostics v_comms = row_count;

  delete from public.alerts
   where state = 'resolved'
     and coalesce(resolved_at, created_at) < now() - interval '180 days';
  get diagnostics v_alerts = row_count;

  if to_regclass('public.enforcement_decisions') is not null then
    delete from public.enforcement_decisions
     where decided_at < now() - interval '180 days';
    get diagnostics v_decisions = row_count;
  end if;

  delete from public.screen_screenshot_read_tickets
   where expires_at <= now();

  -- Record expired screenshot object paths before discarding snapshot metadata.
  insert into public.screen_screenshot_deletions (object_path)
  select distinct s.screenshot_path
  from public.screen_snapshots s
  where s.screenshot_path is not null
    and (s.expires_at <= now() or coalesce(s.screenshot_expires_at, s.expires_at) <= now())
  on conflict (object_path) do nothing;
  get diagnostics v_screenshots_queued = row_count;

  -- Also queue orphaned Storage uploads (past the 1h ingest grace window or 72h hard cap),
  -- cancel any queued orphan deletion whose live snapshot has since arrived, and prune
  -- queued paths that have already been removed from storage.objects.
  if to_regclass('storage.objects') is not null then
    begin
      insert into public.screen_screenshot_deletions (object_path)
      select o.name
      from storage.objects o
      where o.bucket_id = 'screen-screenshots'
        and (
          o.created_at <= now() - interval '72 hours'
          or (
            o.created_at <= now() - interval '1 hour'
            and not exists (
              select 1
              from public.screen_snapshots s
              where s.screenshot_path = o.name
            )
          )
        )
      on conflict (object_path) do nothing;

      delete from public.screen_screenshot_deletions d
      where not exists (
        select 1
        from storage.objects o
        where o.bucket_id = 'screen-screenshots'
          and o.name = d.object_path
      );
    exception when insufficient_privilege then
      null;
    end;
  end if;

  delete from public.screen_screenshot_deletions d
  where exists (
    select 1
    from public.screen_snapshots s
    where s.screenshot_path = d.object_path
      and s.expires_at > now()
      and coalesce(s.screenshot_expires_at, s.expires_at) > now()
  );

  select count(*)::int into v_screenshots_pending
  from public.screen_screenshot_deletions;

  -- Clear expired screenshot references on snapshots whose schematic TTL is still live.
  update public.screen_snapshots
     set screenshot_path = null,
         screenshot_width = null,
         screenshot_height = null,
         screenshot_sha256 = null,
         screenshot_expires_at = null
   where screenshot_path is not null
     and coalesce(screenshot_expires_at, expires_at) <= now()
     and expires_at > now();
  get diagnostics v_screenshots_cleared = row_count;

  -- Snapshots are derived, short-lived data. Unlike event/archive retention this is
  -- a true delete, and the primary key makes concurrent/replayed sweeps idempotent.
  delete from public.screen_snapshots
   where expires_at <= now();
  get diagnostics v_screen_snapshots = row_count;

  return jsonb_build_object(
    'device_events_offloaded', v_events,
    'buffer_trimmed', v_trimmed,
    'retained_for_blocked_apps', v_retained_blocked,
    'commands', v_commands,
    'commands_archived', v_archived_commands,
    'enrollment_sessions', v_sessions,
    'family_invites', v_invites,
    'context_snapshots', v_context,
    'comms_metadata', v_comms,
    'alerts', v_alerts,
    'enforcement_decisions', v_decisions,
    'screen_snapshots_deleted', v_screen_snapshots,
    'screenshots_cleared', v_screenshots_cleared,
    'screenshots_queued_for_deletion', v_screenshots_queued,
    'screenshots_pending_deletion', v_screenshots_pending);
end;
$$;

revoke all on function public.job_retention_v1() from public, anon, authenticated;
grant execute on function public.job_retention_v1() to service_role;
