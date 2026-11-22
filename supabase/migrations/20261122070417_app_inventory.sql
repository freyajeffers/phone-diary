-- app_inventory — what is on the phone, so a parent can write rules about it
--
-- Writing a daily limit required typing a package name from memory. A parent does
-- not know that Instagram is com.instagram.android, so the portal now shows what
-- the device reported and offers it as a list to choose from.
--
-- This is an inventory, not a history: one row per app, replaced on each report.
-- Package names, labels, versions. Never what was typed inside the app.

create table if not exists public.device_apps (
  device_id uuid not null references public.devices (id) on delete cascade,
  package_name text not null,
  label text,
  version_name text,
  is_system boolean not null default false,
  first_seen_at timestamptz not null default now(),
  last_seen_at timestamptz not null default now(),
  removed_at timestamptz,
  primary key (device_id, package_name)
);

comment on table public.device_apps is
  'Current installed-app inventory per device. Snapshot, not history.';

create index if not exists device_apps_present_idx
  on public.device_apps (device_id) where removed_at is null;

alter table public.device_apps enable row level security;

drop policy if exists device_apps_parent_read on public.device_apps;
create policy device_apps_parent_read on public.device_apps
  for select to authenticated
  using (public.is_family_member(
    (select family_id from public.devices d where d.id = device_id)));

-- Clients never write; the inventory arrives through the RPC below.
revoke insert, update, delete on public.device_apps from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- Reporting
-- ---------------------------------------------------------------------------
create or replace function public.rpc_report_apps_v1(p_apps jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_count int;
  v_present int;
  v_removed int;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if jsonb_typeof(p_apps) is distinct from 'array' then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'apps must be an array';
  end if;

  v_count := jsonb_array_length(p_apps);
  -- 600 is generous for a phone with a large system image, and small enough that
  -- a wrong payload cannot fill the free tier.
  if v_count > 600 then
    raise exception using errcode = 'PT413', message = 'PAYLOAD_TOO_LARGE',
      detail = 'max 600 apps per report';
  end if;

  with incoming as (
    select distinct on (package)
      left(package, 200) as package_name,
      left(coalesce(nullif(label, ''), package), 120) as label,
      left(coalesce(version_name, ''), 60) as version_name,
      coalesce(is_system, false) as is_system
    from jsonb_to_recordset(p_apps) as x(
      package text, label text, version_name text, is_system boolean)
    where coalesce(package, '') <> ''
    order by package
  )
  insert into public.device_apps as a
    (device_id, package_name, label, version_name, is_system, first_seen_at, last_seen_at, removed_at)
  select v_device, package_name, label, version_name, is_system, now(), now(), null
  from incoming
  on conflict (device_id, package_name) do update
    set label = excluded.label,
        version_name = excluded.version_name,
        is_system = excluded.is_system,
        last_seen_at = now(),
        -- An app that came back keeps its first_seen_at: reinstalling is not a
        -- new app, and losing the original date would let a reinstall erase the
        -- fact that it was removed.
        removed_at = null;

  select count(*) into v_present
  from public.device_apps
  where device_id = v_device and removed_at is null;

  with gone as (
    update public.device_apps a
       set removed_at = now()
     where a.device_id = v_device
       and a.removed_at is null
       and not exists (
         select 1 from jsonb_to_recordset(p_apps) as x(package text)
         where left(x.package, 200) = a.package_name)
    returning 1
  )
  select count(*) into v_removed from gone;

  return jsonb_build_object('installed', v_present, 'removed', v_removed);
end;
$$;

revoke all on function public.rpc_report_apps_v1(jsonb) from public, anon;
grant execute on function public.rpc_report_apps_v1(jsonb) to authenticated;

-- ---------------------------------------------------------------------------
-- What the portal reads for the checkbox list
-- ---------------------------------------------------------------------------
create or replace function public.rpc_device_apps_v1(p_device uuid)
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
  perform public.require_family_role(v_family, array['owner', 'parent']);

  return coalesce((
    select jsonb_agg(
             jsonb_build_object(
               'package', a.package_name,
               'label', a.label,
               'is_system', a.is_system,
               'removed', a.removed_at is not null)
             order by a.is_system, lower(coalesce(a.label, a.package_name)))
    from public.device_apps a
    where a.device_id = p_device
  ), '[]'::jsonb);
end;
$$;

revoke all on function public.rpc_device_apps_v1(uuid) from public, anon;
grant execute on function public.rpc_device_apps_v1(uuid) to authenticated;

-- ---------------------------------------------------------------------------
-- App activity: installs, removals, and opens, summarised
-- ---------------------------------------------------------------------------
create or replace function public.rpc_app_digest_v1(p_device uuid, p_days int default 7)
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

  select coalesce(jsonb_agg(row_to_json(t)::jsonb order by t.opens desc, t.package), '[]'::jsonb)
    into v_result
  from (
    select coalesce(e.payload ->> 'package_name', e.payload ->> 'package') as package,
           max(e.payload ->> 'label') as label,
           count(*) filter (where e.event_type = 'APP_FOREGROUND_STARTED') as opens,
           count(*) filter (where e.event_type = 'APP_INSTALLED') as installs,
           count(*) filter (where e.event_type = 'APP_UNINSTALLED') as removals,
           count(*) filter (where e.event_type = 'APP_UPDATED') as updates,
           max(e.observed_at) as last_seen_at
    from public.device_events e
    where e.device_id = p_device
      and e.event_type in (
        'APP_FOREGROUND_STARTED', 'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED')
      and e.observed_at > now() - make_interval(days => greatest(1, least(p_days, 90)))
    group by 1
    having coalesce(e.payload ->> 'package_name', e.payload ->> 'package') is not null
  ) t;

  return v_result;
end;
$$;

revoke all on function public.rpc_app_digest_v1(uuid, int) from public, anon;
grant execute on function public.rpc_app_digest_v1(uuid, int) to authenticated;

-- ---------------------------------------------------------------------------
-- The timeline a parent actually reads: apps and notifications, interleaved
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
           e.observed_at
    from public.device_events e
    where e.device_id = p_device
      and e.event_type in (
        'APP_FOREGROUND_STARTED', 'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED',
        'NOTIFICATION_POSTED')
    order by e.observed_at desc
    limit greatest(1, least(p_limit, 500))
  ) t;

  return v_result;
end;
$$;

revoke all on function public.rpc_activity_v1(uuid, int) from public, anon;
grant execute on function public.rpc_activity_v1(uuid, int) to authenticated;

-- ---------------------------------------------------------------------------
-- Event vocabulary
--
-- Enforced by a trigger rather than by a check inside the ingest RPC: every path
-- that writes an event inherits the rule, and a typo fails at the boundary
-- instead of sitting in the table looking like data.
-- ---------------------------------------------------------------------------
create or replace function public.device_events_require_known_type()
returns trigger
language plpgsql
as $$
begin
  if not public.event_type_allowed(new.event_type) then
    raise exception using errcode = 'PT422', message = 'VALIDATION_FAILED',
      detail = format('unknown event_type %s', new.event_type);
  end if;
  return new;
end;
$$;

drop trigger if exists device_events_known_type on public.device_events;
create trigger device_events_known_type
  before insert on public.device_events
  for each row execute function public.device_events_require_known_type();

create or replace function public.event_type_allowed(p_type text)
returns boolean
language sql
immutable
as $$
  select p_type in (
    'APP_INSTALLED', 'APP_UNINSTALLED', 'APP_UPDATED',
    'APP_FOREGROUND_STARTED', 'APP_FOREGROUND_ENDED',
    'NOTIFICATION_POSTED', 'SCREEN_ON', 'SCREEN_OFF',
    'UNLOCK', 'LOCK', 'LOCATION_SAMPLE', 'BOOT',
    'DEVICE_HEARTBEAT', 'HEARTBEAT_COMPLETED'
  );
$$;
