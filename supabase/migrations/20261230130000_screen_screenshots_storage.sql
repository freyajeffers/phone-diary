-- Low-resolution WebP screenshot support for consented screen_text snapshots.
--
-- Extends screen_snapshots with optional screenshot metadata (storage path,
-- dimensions, SHA-256), provisions the private `screen-screenshots` bucket
-- with family/device-scoped RLS when Supabase Storage is installed, and keeps
-- capability-aware consent redaction and PT% error passthrough intact.

alter table public.screen_snapshots
  add column if not exists screenshot_path text,
  add column if not exists screenshot_width int,
  add column if not exists screenshot_height int,
  add column if not exists screenshot_sha256 text;

do $$
begin
  if not exists (
    select 1 from pg_constraint where conname = 'screen_snapshots_screenshot_path_format'
  ) then
    alter table public.screen_snapshots
      add constraint screen_snapshots_screenshot_path_format check (
        screenshot_path is null
        or screenshot_path ~ '^[0-9a-f-]{36}/[0-9a-f-]{36}/[0-9a-f-]{36}\.webp$'
      );
  end if;

  if not exists (
    select 1 from pg_constraint where conname = 'screen_snapshots_screenshot_dims'
  ) then
    alter table public.screen_snapshots
      add constraint screen_snapshots_screenshot_dims check (
        (screenshot_width is null or screenshot_width between 1 and 2048)
        and (screenshot_height is null or screenshot_height between 1 and 4096)
      );
  end if;

  if not exists (
    select 1 from pg_constraint where conname = 'screen_snapshots_screenshot_sha256_format'
  ) then
    alter table public.screen_snapshots
      add constraint screen_snapshots_screenshot_sha256_format check (
        screenshot_sha256 is null
        or screenshot_sha256 ~ '^[0-9a-f]{64}$'
      );
  end if;
end
$$;

create or replace function public.can_read_screen_screenshot_object(p_object_name text)
returns boolean
language plpgsql
stable
security definer
set search_path = pg_catalog, public
as $$
declare
  v_op text := nullif(current_setting('storage.operation', true), '');
  v_family uuid;
  v_device uuid;
begin
  -- Allow authenticated object downloads only; deny signed-URL creation and listing.
  if v_op is null
     or v_op not in (
       'storage.object.get_authenticated',
       'storage.object.get_authenticated_info',
       'object.get_authenticated',
       'object.get_authenticated_info'
     ) then
    return false;
  end if;

  if p_object_name is null
     or p_object_name !~ '^[0-9a-f-]{36}/[0-9a-f-]{36}/[0-9a-f-]{36}\.webp$' then
    return false;
  end if;

  v_family := split_part(p_object_name, '/', 1)::uuid;
  v_device := split_part(p_object_name, '/', 2)::uuid;

  if not (
    exists (
      select 1
      from public.family_memberships fm
      where fm.user_id = auth.uid()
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

  return exists (
    select 1
    from public.screen_snapshots s
    where s.screenshot_path = p_object_name
      and s.family_id = v_family
      and s.device_id = v_device
      and s.expires_at > now()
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

-- Provision the private Storage bucket and RLS policies when Supabase Storage
-- is present (skipped safely in standalone Postgres test harnesses).
do $$
begin
  if to_regclass('storage.buckets') is not null then
    insert into storage.buckets (id, name, public, file_size_limit, allowed_mime_types)
    values (
      'screen-screenshots',
      'screen-screenshots',
      false,
      262144,
      array['image/webp']
    )
    on conflict (id) do update
      set public = excluded.public,
          file_size_limit = excluded.file_size_limit,
          allowed_mime_types = excluded.allowed_mime_types;
  end if;

  if to_regclass('storage.objects') is not null then
    begin
    if not exists (
      select 1 from pg_policies
      where schemaname = 'storage'
        and tablename = 'objects'
        and policyname = 'screen_screenshots_device_insert'
    ) then
      create policy screen_screenshots_device_insert
        on storage.objects
        for insert
        to authenticated
        with check (
          bucket_id = 'screen-screenshots'
          and name ~ '^[0-9a-f-]{36}/[0-9a-f-]{36}/[0-9a-f-]{36}\.webp$'
          and exists (
            select 1
            from public.devices d
            where d.id = public.current_device_id()
              and d.revoked_at is null
              and name like (d.family_id::text || '/' || d.id::text || '/%.webp')
          )
          and coalesce((
            select c.enabled
            from public.permission_consents c
            where c.device_id = public.current_device_id()
              and c.category = 'screen_text'
            order by c.created_at desc
            limit 1
          ), false)
        );
    end if;

    if not exists (
      select 1 from pg_policies
      where schemaname = 'storage'
        and tablename = 'objects'
        and policyname = 'screen_screenshots_family_select'
    ) then
      create policy screen_screenshots_family_select
        on storage.objects
        for select
        to authenticated
        using (
          bucket_id = 'screen-screenshots'
          and public.can_read_screen_screenshot_object(name)
        );
    end if;
    exception when insufficient_privilege then
      null;
    end;
  end if;
end
$$;

-- Keep the direct-write consent backstop stripping screenshot fields alongside
-- screen text, structural snapshots, and unredacted comms fields.
create or replace function public.device_events_enforce_consent()
returns trigger
language plpgsql
security definer
set search_path = pg_catalog, public
as $$
begin
  if public.pd_content_should_strip(
       new.device_id, new.event_type, new.payload, new.consent_category) then
    new.payload := coalesce(new.payload, '{}'::jsonb)
      - 'title' - 'text' - 'big_text' - 'sub_text'
      - 'screen_text' - 'snapshot' - 'screen_snapshot'
      - 'snapshot_json' - 'has_snapshot' - 'body' - 'subject'
      - 'screenshot_path' - 'screenshot_width' - 'screenshot_height'
      - 'screenshot_sha256' - 'has_screenshot';
  end if;
  return new;
end;
$$;

-- Return screenshot metadata alongside structural snapshot in both parent and child readers.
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
              when s.screenshot_path is not null then jsonb_build_object(
                'screenshot_path', s.screenshot_path,
                'screenshot_width', s.screenshot_width,
                'screenshot_height', s.screenshot_height,
                'screenshot_sha256', s.screenshot_sha256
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

-- Extend ingest_events_for_device to persist validated screenshot metadata into
-- screen_snapshots while preserving capability-aware consent stripping and PT% errors.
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
        screenshot_path, screenshot_width, screenshot_height, screenshot_sha256
      )
      select v_family, p_device, l.event_id, l.observed_at, v_received_at,
             l.snapshot_payload,
             least(v_received_at + interval '72 hours',
                   v_received_at + make_interval(days => v_retention_days)),
             l.valid_screenshot_path,
             case when l.valid_screenshot_path is not null then l.valid_screenshot_width else null end,
             case when l.valid_screenshot_path is not null then l.valid_screenshot_height else null end,
             case when l.valid_screenshot_path is not null then l.valid_screenshot_sha256 else null end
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
            screenshot_sha256 = coalesce(excluded.screenshot_sha256, public.screen_snapshots.screenshot_sha256)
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
