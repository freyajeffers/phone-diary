-- screen_text_and_retention — the four decisions taken 2026-11-22
--
-- 1. Screen text is an ordinary collection category (§22.2): required by the
--    policy like usage is, not gated behind a separate consent prompt.
--    What does not change: password fields are never read, and the accessibility
--    service that does the reading is visible in Android's own settings — it
--    cannot be hidden, which is why the app still never captures covertly.
-- 2. Retention: 7-day default, 90-day maximum.
-- 3. The block list is shown to the child, not kept private.
-- 4. Export is open to parent and child.

-- ---------------------------------------------------------------------------
-- Vocabulary
-- ---------------------------------------------------------------------------
create or replace function public.policy_category_allowed(p_category text)
returns boolean
language sql
immutable
as $$
  select p_category in (
    'usage', 'screen', 'notifications', 'notification_text',
    'location', 'location_precise', 'screen_text'
  );
$$;

create or replace function public.event_type_allowed(p_type text)
returns boolean
language sql
immutable
as $$
  select p_type in (
    'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED',
    'APP_FOREGROUND_STARTED', 'APP_FOREGROUND_ENDED',
    'NOTIFICATION_POSTED', 'SCREEN_TEXT', 'SCREEN_ON', 'SCREEN_OFF',
    'UNLOCK', 'LOCK', 'LOCATION_SAMPLE', 'BOOT',
    'DEVICE_HEARTBEAT', 'HEARTBEAT_COMPLETED'
  );
$$;

-- ---------------------------------------------------------------------------
-- Retention
-- ---------------------------------------------------------------------------
create table if not exists public.retention_settings (
  device_id uuid primary key references public.devices (id) on delete cascade,
  -- The floor is the product's promise; the ceiling is the most a parent may
  -- choose. Neither is something the device can override.
  default_days int not null default 7 check (default_days between 1 and 90),
  updated_by uuid references public.users (id),
  updated_at timestamptz not null default now()
);

alter table public.retention_settings enable row level security;

drop policy if exists retention_settings_family_read on public.retention_settings;
create policy retention_settings_family_read on public.retention_settings
  for select to authenticated
  using (public.is_family_member(
    (select family_id from public.devices d where d.id = device_id)));

revoke insert, update, delete on public.retention_settings from public, anon, authenticated;

create or replace function public.rpc_set_retention_v1(p_device uuid, p_days int)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if p_days is null or p_days < 1 or p_days > 90 then
    raise exception using errcode = 'PT422', message = 'VALIDATION_FAILED',
      detail = 'retention must be between 1 and 90 days';
  end if;

  insert into public.retention_settings as r (device_id, default_days, updated_by, updated_at)
  values (p_device, p_days, auth.uid(), now())
  on conflict (device_id) do update
    set default_days = excluded.default_days,
        updated_by = excluded.updated_by,
        updated_at = now();

  return jsonb_build_object('days', p_days);
end;
$$;

revoke all on function public.rpc_set_retention_v1(uuid, int) from public, anon;
grant execute on function public.rpc_set_retention_v1(uuid, int) to authenticated;

-- ---------------------------------------------------------------------------
-- Apps never captured
-- ---------------------------------------------------------------------------
create table if not exists public.app_capture_blocks (
  device_id uuid not null references public.devices (id) on delete cascade,
  package_name text not null,
  blocked_by uuid references public.users (id),
  created_at timestamptz not null default now(),
  primary key (device_id, package_name)
);

alter table public.app_capture_blocks enable row level security;

-- Visible to the whole family, including the child: a block is a rule about
-- them, not a secret held over them.
drop policy if exists app_capture_blocks_family_read on public.app_capture_blocks;
create policy app_capture_blocks_family_read on public.app_capture_blocks
  for select to authenticated
  using (public.is_family_member(
    (select family_id from public.devices d where d.id = device_id)));

revoke insert, update, delete on public.app_capture_blocks from public, anon, authenticated;

create or replace function public.rpc_block_app_v1(p_device uuid, p_package text)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_package text := left(btrim(coalesce(p_package, '')), 200);
  v_deleted int;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  if v_package = '' then
    raise exception using errcode = 'PT422', message = 'VALIDATION_FAILED',
      detail = 'package required';
  end if;

  insert into public.app_capture_blocks (device_id, package_name, blocked_by)
  values (p_device, v_package, auth.uid())
  on conflict (device_id, package_name) do nothing;

  -- Content already stored for that app goes too. A block that only applies to
  -- the future leaves the very thing the parent objected to in the diary.
  with gone as (
    delete from public.device_events
     where device_id = p_device
       and coalesce(payload ->> 'package_name', payload ->> 'package') = v_package
    returning 1
  )
  select count(*) into v_deleted from gone;

  return jsonb_build_object('blocked', v_package, 'deleted_events', v_deleted);
end;
$$;

revoke all on function public.rpc_block_app_v1(uuid, text) from public, anon;
grant execute on function public.rpc_block_app_v1(uuid, text) to authenticated;

create or replace function public.rpc_unblock_app_v1(p_device uuid, p_package text)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  delete from public.app_capture_blocks
   where device_id = p_device
     and package_name = left(btrim(coalesce(p_package, '')), 200);

  return jsonb_build_object('unblocked', btrim(coalesce(p_package, '')));
end;
$$;

revoke all on function public.rpc_unblock_app_v1(uuid, text) from public, anon;
grant execute on function public.rpc_unblock_app_v1(uuid, text) to authenticated;

create or replace function public.rpc_capture_policy_v1(p_device uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  -- 'child' included deliberately: the device's own user reads the same policy.
  perform public.require_family_role(v_family, array['owner', 'parent', 'child']);

  return jsonb_build_object(
    'retention_days', coalesce(
      (select default_days from public.retention_settings where device_id = p_device), 7),
    'blocked', coalesce((
      select jsonb_agg(b.package_name order by b.package_name)
      from public.app_capture_blocks b where b.device_id = p_device), '[]'::jsonb));
end;
$$;

revoke all on function public.rpc_capture_policy_v1(uuid) from public, anon;
grant execute on function public.rpc_capture_policy_v1(uuid) to authenticated;

-- The device reads its own policy with no arguments, so the child's app can show
-- them the same list the parent sees.
create or replace function public.rpc_my_capture_policy_v1()
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  return jsonb_build_object(
    'retention_days', coalesce(
      (select default_days from public.retention_settings where device_id = v_device), 7),
    'blocked', coalesce((
      select jsonb_agg(b.package_name order by b.package_name)
      from public.app_capture_blocks b where b.device_id = v_device), '[]'::jsonb));
end;
$$;

revoke all on function public.rpc_my_capture_policy_v1() from public, anon;
grant execute on function public.rpc_my_capture_policy_v1() to authenticated;

-- ---------------------------------------------------------------------------
-- Ingest: block list and retention, applied before the row is stored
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
  v_blocked int;
  v_text_allowed boolean;
  v_location_allowed boolean;
  v_retention_days int;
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
    return jsonb_build_object('accepted', 0, 'rejected', 0, 'blocked', 0);
  end if;
  if v_count > 500 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'max 500 events per batch';
  end if;

  select family_id into v_family from public.devices where id = v_device;

  select c.enabled into v_text_allowed
  from public.permission_consents c
  where c.device_id = v_device and c.category = 'notification_text'
  order by c.created_at desc limit 1;
  v_text_allowed := coalesce(v_text_allowed, false);

  select c.enabled into v_location_allowed
  from public.permission_consents c
  where c.device_id = v_device and c.category = 'location_precise'
  order by c.created_at desc limit 1;
  v_location_allowed := coalesce(v_location_allowed, false);

  v_retention_days := coalesce(
    (select default_days from public.retention_settings where device_id = v_device), 7);

  -- Counted separately: "rejected" means malformed, "blocked" means the parent
  -- asked for it, and conflating them would hide a working rule in a bug number.
  select count(*) into v_blocked
  from jsonb_to_recordset(p_batch) as x(payload jsonb)
  where exists (
    select 1 from public.app_capture_blocks b
    where b.device_id = v_device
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
             where b.device_id = v_device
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
    select v_family, v_device, l.event_id, l.event_type, coalesce(l.schema_version, 1),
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

  update public.devices set last_seen_at = now() where id = v_device;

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

revoke all on function public.rpc_ingest_events_v1(jsonb) from public, anon;
grant execute on function public.rpc_ingest_events_v1(jsonb) to authenticated;

-- ---------------------------------------------------------------------------
-- The timeline, now that screen text exists
-- ---------------------------------------------------------------------------
create or replace function public.rpc_activity_v1(p_device uuid, p_limit int default 100)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_result jsonb;
begin
  select family_id into v_family from public.devices where id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  select coalesce(jsonb_agg(row_to_json(t)::jsonb order by t.observed_at desc), '[]'::jsonb)
    into v_result
  from (
    select e.event_type,
           coalesce(e.payload ->> 'package_name', e.payload ->> 'package') as package,
           e.payload ->> 'label' as label,
           e.payload ->> 'title' as title,
           e.payload ->> 'precision' as precision,
           -- Bounded again on read: a row written before a limit changed must not
           -- be able to flood a page.
           left(coalesce(e.payload ->> 'screen_text', e.payload ->> 'text', ''), 2048) as text,
           (e.payload ->> 'truncated')::boolean as truncated,
           e.observed_at
    from public.device_events e
    where e.device_id = p_device
      and e.event_type in (
        'APP_FOREGROUND_STARTED', 'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED',
        'NOTIFICATION_POSTED', 'SCREEN_TEXT')
    order by e.observed_at desc
    limit greatest(1, least(p_limit, 500))
  ) t;

  return v_result;
end;
$$;

revoke all on function public.rpc_activity_v1(uuid, int) from public, anon;
grant execute on function public.rpc_activity_v1(uuid, int) to authenticated;
