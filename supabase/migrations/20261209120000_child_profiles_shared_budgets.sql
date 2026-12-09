-- 89 — child profiles and cross-device shared budgets
--
-- §21: one child, more than one screen. A phone and a tablet are the same person's time,
-- so a 60-minute budget for an app is 60 minutes across both — not 60 each. Nothing in the
-- schema could say that: `usage_buckets` is per device, and every figure the portal shows
-- is computed per device, which is exactly how a shared budget would be over-spent while
-- each phone correctly reported that it was under its own limit.
--
-- A `child_profile` is the missing noun: a named person inside a family, with one timezone,
-- one offline grace margin and any number of devices. Every existing device gets a profile
-- of its own on this migration (one device is a household of one, and nothing's numbers
-- change), and a device enrolled later is given one automatically so no phone can be left
-- out of every budget by a page that forgot to assign it.
--
-- The shared budget itself is derived, never stored as a second truth: for each package,
-- the budget is the *lowest* daily budget declared by any device in the profile (the
-- strictest rule binds) and the usage is the *sum* of what every device in the profile
-- reported for the day. `shared_budget_snapshots` keeps the last computed figure so a
-- sibling can be told the budget moved; it is recomputed from the buckets on every change,
-- so a retried upload cannot double-count and an unchanged retry does not bump the
-- sequence.
--
-- Split brain is reported rather than hidden: a device that has been silent past the
-- profile's grace margin may still be spending locally against a budget it cannot see, so
-- the figure carries `split_brain` (more than one device, at least one silent) and
-- `overshoot_seconds` (what the household actually spent beyond the shared limit) instead
-- of pretending the total was enforced.

-- ---------------------------------------------------------------------------
-- The person the devices belong to
-- ---------------------------------------------------------------------------
create table if not exists public.child_profiles (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  name text not null check (length(name) between 1 and 60),
  -- The zone every "today" in this profile is measured in. A child in one household can
  -- have devices in different zones; the profile decides, and each device's own zone stays
  -- on the device.
  timezone text not null default 'America/Los_Angeles',
  -- How long a device may keep enforcing locally after its last successful sync. The plan
  -- caps it at 900 s: past that a device has been offline long enough that its local count
  -- is a guess, not a measurement.
  offline_grace_margin_seconds integer not null default 600
    check (offline_grace_margin_seconds between 0 and 900),
  -- Bumped whenever this profile's shared figures change. A sibling reads it and knows
  -- whether its own view of the budget is stale.
  budget_seq bigint not null default 0 check (budget_seq >= 0),
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);

create index if not exists child_profiles_family_idx
  on public.child_profiles (family_id, created_at);

comment on table public.child_profiles is
  'One child (or one person) inside a family: the unit a shared budget is measured over.';

-- A device belongs to a profile. Nullable in the column so a future import can stage a
-- device before assigning it, but the trigger below means no device created through any
-- current path is ever left without one.
alter table public.devices
  add column if not exists child_profile_id uuid
  references public.child_profiles(id) on delete set null;

create index if not exists devices_child_profile_idx
  on public.devices (child_profile_id);

-- ---------------------------------------------------------------------------
-- Backfill: one profile per existing device, named after the device
-- ---------------------------------------------------------------------------
do $$
declare
  r record;
  v_profile uuid;
begin
  for r in
    select d.id, d.family_id, d.nickname, d.timezone
    from public.devices d
    where d.child_profile_id is null
    order by d.created_at
  loop
    insert into public.child_profiles (family_id, name, timezone)
    values (
      r.family_id,
      left(coalesce(nullif(btrim(r.nickname), ''), 'This child'), 60),
      coalesce(r.timezone, 'America/Los_Angeles')
    )
    returning id into v_profile;

    update public.devices set child_profile_id = v_profile where id = r.id;
  end loop;
end $$;

-- A device enrolled from now on gets a profile named after itself. The alternative — the
-- portal assigning one later — is a phone that reports usage into no budget at all until
-- somebody visits a page.
create or replace function public.pd_device_profile_default()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  if new.child_profile_id is null then
    insert into public.child_profiles (family_id, name, timezone)
    values (
      new.family_id,
      left(coalesce(nullif(btrim(new.nickname), ''), 'This child'), 60),
      coalesce(new.timezone, 'America/Los_Angeles')
    )
    returning id into new.child_profile_id;
  end if;
  return new;
end;
$$;

drop trigger if exists devices_default_child_profile on public.devices;
create trigger devices_default_child_profile
  before insert on public.devices
  for each row execute function public.pd_device_profile_default();

-- ---------------------------------------------------------------------------
-- The figure a sibling is told about
-- ---------------------------------------------------------------------------
create table if not exists public.shared_budget_snapshots (
  child_profile_id uuid not null references public.child_profiles(id) on delete cascade,
  local_date date not null,
  used_seconds integer not null default 0 check (used_seconds >= 0),
  limit_seconds integer not null default 0 check (limit_seconds >= 0),
  remaining_seconds integer not null default 0 check (remaining_seconds >= 0),
  overshoot_seconds integer not null default 0 check (overshoot_seconds >= 0),
  apps_with_budget integer not null default 0 check (apps_with_budget >= 0),
  device_count integer not null default 0 check (device_count >= 0),
  seq bigint not null default 0,
  computed_at timestamptz not null default now(),
  primary key (child_profile_id, local_date)
);

alter table public.shared_budget_snapshots enable row level security;
-- No client grant, no policy: the figures reach a parent through the RPCs below, and a
-- device reaches its own through `rpc_device_shared_budget_v1`.

comment on table public.shared_budget_snapshots is
  'Last computed shared-budget totals per child profile and local day. Derived from '
  'usage_buckets; never written by a client.';

-- ---------------------------------------------------------------------------
-- One row per package: the binding budget and the household's use of it
-- ---------------------------------------------------------------------------
create or replace function public.pd_child_budget_rows(p_profile uuid, p_date date)
returns table (package text, budget_seconds integer, used_seconds integer)
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  with prof_devices as (
    select d.id
    from public.devices d
    where d.child_profile_id = p_profile
      and d.enrollment_state <> 'revoked'
  ),
  declared as (
    select a ->> 'package' as package,
           case
             when (a ->> 'daily_budget_seconds') ~ '^[0-9]{1,7}$'
               then (a ->> 'daily_budget_seconds')::integer
           end as budget_seconds
    from prof_devices pd
    join public.policies p on p.device_id = pd.id
    join public.policy_revisions pr
      on pr.device_id = p.device_id and pr.revision = p.current_revision
    cross join lateral jsonb_array_elements(
      coalesce(pr.body -> 'rules' -> 'apps', '[]'::jsonb)) a
  ),
  budgets as (
    select d.package, min(d.budget_seconds) as budget_seconds
    from declared d
    where d.package is not null and d.budget_seconds is not null
    group by d.package
  ),
  used as (
    select ub.package_name as package, sum(ub.foreground_seconds)::integer as used_seconds
    from public.usage_buckets ub
    join prof_devices pd on pd.id = ub.device_id
    where ub.local_date = p_date
    group by ub.package_name
  )
  select coalesce(b.package, u.package) as package,
         b.budget_seconds,
         coalesce(u.used_seconds, 0) as used_seconds
  from budgets b
  full join used u on u.package = b.package
  where coalesce(b.package, u.package) is not null
  order by coalesce(b.package, u.package);
$$;

revoke all on function public.pd_child_budget_rows(uuid, date) from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- Recompute one profile's day
--
-- Serialised per profile so two phones syncing at once cannot both decide they are the
-- first to change today's total. The snapshot is derived, so a retried batch with the same
-- numbers leaves it — and the sequence — exactly where it was.
-- ---------------------------------------------------------------------------
create or replace function public.recompute_shared_budget(p_profile uuid, p_date date)
returns bigint
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_seq bigint;
  v_used integer := 0;
  v_limit integer := 0;
  v_remaining integer := 0;
  v_overshoot integer := 0;
  v_apps integer := 0;
  v_devices integer := 0;
  v_changed boolean := false;
  v_prev public.shared_budget_snapshots;
  v_profile public.child_profiles;
begin
  select * into v_profile from public.child_profiles where id = p_profile for update;
  if not found then
    return 0;
  end if;

  select coalesce(sum(r.used_seconds), 0),
         coalesce(sum(r.limit_seconds), 0),
         coalesce(sum(greatest(r.budget_seconds - r.used_seconds, 0)), 0),
         coalesce(sum(greatest(r.used_seconds - r.budget_seconds, 0)), 0),
         count(*)
    into v_used, v_limit, v_remaining, v_overshoot, v_apps
  from (
    select b.budget_seconds,
           b.used_seconds,
           b.budget_seconds as limit_seconds
    from public.pd_child_budget_rows(p_profile, p_date) b
    where b.budget_seconds is not null
  ) r;

  select count(*)::integer into v_devices
  from public.devices d
  where d.child_profile_id = p_profile
    and d.enrollment_state <> 'revoked';

  select * into v_prev
  from public.shared_budget_snapshots s
  where s.child_profile_id = p_profile and s.local_date = p_date;

  v_changed := not found
    or v_prev.used_seconds is distinct from v_used
    or v_prev.limit_seconds is distinct from v_limit
    or v_prev.overshoot_seconds is distinct from v_overshoot
    or v_prev.device_count is distinct from v_devices;

  if v_changed then
    update public.child_profiles
       set budget_seq = budget_seq + 1,
           updated_at = now()
     where id = p_profile
     returning budget_seq into v_seq;
  else
    v_seq := v_profile.budget_seq;
  end if;

  insert into public.shared_budget_snapshots (
    child_profile_id, local_date, used_seconds, limit_seconds, remaining_seconds,
    overshoot_seconds, apps_with_budget, device_count, seq, computed_at
  ) values (
    p_profile, p_date, v_used, v_limit, v_remaining, v_overshoot, v_apps, v_devices,
    v_seq, now()
  )
  on conflict (child_profile_id, local_date) do update
    set used_seconds = excluded.used_seconds,
        limit_seconds = excluded.limit_seconds,
        remaining_seconds = excluded.remaining_seconds,
        overshoot_seconds = excluded.overshoot_seconds,
        apps_with_budget = excluded.apps_with_budget,
        device_count = excluded.device_count,
        seq = excluded.seq,
        computed_at = excluded.computed_at;

  return v_seq;
end;
$$;

revoke all on function public.recompute_shared_budget(uuid, date)
  from public, anon, authenticated;

-- Usage lands, the profile's day is recomputed. `update of foreground_seconds` keeps every
-- other update (a category rename, a completeness flag) out of it, and the first guard
-- makes a retry that re-sent the same figure a genuine no-op.
create or replace function public.pd_usage_bumps_shared_budget()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_profile uuid;
begin
  if tg_op = 'UPDATE' and new.foreground_seconds = old.foreground_seconds then
    return null;
  end if;

  select d.child_profile_id into v_profile
  from public.devices d
  where d.id = new.device_id;

  if v_profile is not null then
    perform public.recompute_shared_budget(v_profile, new.local_date);
  end if;

  return null;
end;
$$;

drop trigger if exists usage_buckets_shared_budget on public.usage_buckets;
create trigger usage_buckets_shared_budget
  after insert or update of foreground_seconds on public.usage_buckets
  for each row execute function public.pd_usage_bumps_shared_budget();

-- ---------------------------------------------------------------------------
-- Reading the budget
-- ---------------------------------------------------------------------------
create or replace function public.pd_profile_budget_json(p_profile public.child_profiles)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_date date := (now() at time zone p_profile.timezone)::date;
  v_seq bigint;
  v_apps jsonb;
  v_devices jsonb;
  v_split boolean;
  v_budget integer := 0;
  v_used integer := 0;
  v_remaining integer := 0;
  v_overshoot integer := 0;
begin
  v_seq := public.recompute_shared_budget(p_profile.id, v_date);

  select coalesce(jsonb_agg(jsonb_build_object(
           'package', b.package,
           'budget_seconds', b.budget_seconds,
           'used_seconds', b.used_seconds,
           'remaining_seconds', greatest(b.budget_seconds - b.used_seconds, 0),
           'overshoot_seconds', greatest(b.used_seconds - b.budget_seconds, 0)
         ) order by b.package), '[]'::jsonb),
         coalesce(sum(b.budget_seconds), 0),
         coalesce(sum(b.used_seconds), 0),
         coalesce(sum(greatest(b.budget_seconds - b.used_seconds, 0)), 0),
         coalesce(sum(greatest(b.used_seconds - b.budget_seconds, 0)), 0)
    into v_apps, v_budget, v_used, v_remaining, v_overshoot
  from public.pd_child_budget_rows(p_profile.id, v_date) b
  where b.budget_seconds is not null;

  select coalesce(jsonb_agg(jsonb_build_object(
           'id', d.id,
           'nickname', d.nickname,
           'last_seen_at', d.last_seen_at,
           'stale', (d.last_seen_at is null
                     or d.last_seen_at < now() - make_interval(
                          secs => p_profile.offline_grace_margin_seconds))
         ) order by d.created_at), '[]'::jsonb)
    into v_devices
  from public.devices d
  where d.child_profile_id = p_profile.id
    and d.enrollment_state <> 'revoked';

  -- Two devices, one of them silent past the grace margin: each is counting locally
  -- against a budget it cannot see spend from the other. The overshoot is what that cost.
  v_split := jsonb_array_length(v_devices) > 1 and exists (
    select 1 from jsonb_array_elements(v_devices) e where (e ->> 'stale')::boolean
  );

  return jsonb_build_object(
    'profile_id', p_profile.id,
    'family_id', p_profile.family_id,
    'name', p_profile.name,
    'timezone', p_profile.timezone,
    'local_date', v_date,
    'offline_grace_margin_seconds', p_profile.offline_grace_margin_seconds,
    'seq', v_seq,
    'budget_seconds', v_budget,
    'used_seconds', v_used,
    'remaining_seconds', v_remaining,
    'overshoot_seconds', v_overshoot,
    'split_brain', v_split,
    'apps', v_apps,
    'devices', v_devices,
    'computed_at', now()
  );
end;
$$;

revoke all on function public.pd_profile_budget_json(public.child_profiles)
  from public, anon, authenticated;

create or replace function public.rpc_child_profile_budget_v1(p_profile uuid)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_profile public.child_profiles;
begin
  select * into v_profile from public.child_profiles where id = p_profile;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  -- Every role may see the limit summary; that is the one thing a viewer is for.
  perform public.require_family_role(v_profile.family_id,
                                     array['owner', 'parent', 'viewer']);

  return public.pd_profile_budget_json(v_profile);
end;
$$;

revoke all on function public.rpc_child_profile_budget_v1(uuid) from public, anon;
grant execute on function public.rpc_child_profile_budget_v1(uuid) to authenticated;

-- The same summary for the phone the caller is. A device that reconnects can compare its
-- own local count with what the household actually spent.
create or replace function public.rpc_device_shared_budget_v1()
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_profile public.child_profiles;
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  select p.* into v_profile
  from public.devices d
  join public.child_profiles p on p.id = d.child_profile_id
  where d.id = v_device;

  if not found then
    return jsonb_build_object('profile_id', null, 'apps', '[]'::jsonb);
  end if;

  return public.pd_profile_budget_json(v_profile);
end;
$$;

revoke all on function public.rpc_device_shared_budget_v1() from public, anon;
grant execute on function public.rpc_device_shared_budget_v1() to authenticated;

-- ---------------------------------------------------------------------------
-- The household in one read: who is in it, and each child's shared figures
-- ---------------------------------------------------------------------------
create or replace function public.rpc_household_overview_v1(p_family uuid)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_role text;
  v_children jsonb;
begin
  v_role := public.require_family_role(p_family,
                                       array['owner', 'parent', 'viewer']);

  select coalesce(jsonb_agg(public.pd_profile_budget_json(p) order by p.created_at), '[]'::jsonb)
    into v_children
  from public.child_profiles p
  where p.family_id = p_family;

  return jsonb_build_object(
    'family_id', p_family,
    'role', v_role,
    'members', (public.rpc_list_members_v1(p_family) -> 'members'),
    'children', v_children
  );
end;
$$;

revoke all on function public.rpc_household_overview_v1(uuid) from public, anon;
grant execute on function public.rpc_household_overview_v1(uuid) to authenticated;

-- ---------------------------------------------------------------------------
-- Making and shaping a child profile
-- ---------------------------------------------------------------------------
create or replace function public.pd_timezone_exists(p_timezone text)
returns boolean
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select exists (select 1 from pg_timezone_names where name = p_timezone);
$$;

revoke all on function public.pd_timezone_exists(text) from public, anon, authenticated;

create or replace function public.rpc_create_child_profile_v1(
  p_family uuid,
  p_name text,
  p_timezone text default null,
  p_offline_grace_seconds integer default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_actor uuid := public.ensure_user();
  v_name text := btrim(coalesce(p_name, ''));
  v_tz text;
  v_grace integer := coalesce(p_offline_grace_seconds, 600);
  v_family public.families;
  v_id uuid;
begin
  perform public.require_family_role(p_family, array['owner', 'parent']);

  if length(v_name) < 1 or length(v_name) > 60 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'child name must be 1..60 characters';
  end if;

  if v_grace not between 0 and 900 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'offline grace must be 0..900 seconds';
  end if;

  select * into v_family from public.families where id = p_family;
  v_tz := coalesce(nullif(btrim(coalesce(p_timezone, '')), ''), v_family.timezone);

  if not public.pd_timezone_exists(v_tz) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown timezone';
  end if;

  insert into public.child_profiles (family_id, name, timezone, offline_grace_margin_seconds)
  values (p_family, v_name, v_tz, v_grace)
  returning id into v_id;

  perform public.append_audit(
    p_family, 'user', v_actor, 'CHILD_PROFILE_CREATED', 'child_profile', v_id,
    jsonb_build_object('name', v_name, 'timezone', v_tz, 'grace', v_grace));

  return jsonb_build_object('profile_id', v_id, 'name', v_name,
                            'timezone', v_tz,
                            'offline_grace_margin_seconds', v_grace);
end;
$$;

revoke all on function public.rpc_create_child_profile_v1(uuid, text, text, integer)
  from public, anon;
grant execute on function public.rpc_create_child_profile_v1(uuid, text, text, integer)
  to authenticated;

create or replace function public.rpc_update_child_profile_v1(
  p_profile uuid,
  p_name text default null,
  p_timezone text default null,
  p_offline_grace_seconds integer default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_actor uuid := public.ensure_user();
  v_profile public.child_profiles;
  v_name text;
  v_tz text;
  v_grace integer;
begin
  select * into v_profile from public.child_profiles where id = p_profile for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  perform public.require_family_role(v_profile.family_id, array['owner', 'parent']);

  v_name := coalesce(nullif(btrim(coalesce(p_name, '')), ''), v_profile.name);
  v_tz := coalesce(nullif(btrim(coalesce(p_timezone, '')), ''), v_profile.timezone);
  v_grace := coalesce(p_offline_grace_seconds, v_profile.offline_grace_margin_seconds);

  if length(v_name) > 60 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'child name must be 60 characters or fewer';
  end if;

  if v_grace not between 0 and 900 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'offline grace must be 0..900 seconds';
  end if;

  if not public.pd_timezone_exists(v_tz) then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown timezone';
  end if;

  update public.child_profiles
     set name = v_name,
         timezone = v_tz,
         offline_grace_margin_seconds = v_grace,
         updated_at = now()
   where id = p_profile;

  perform public.append_audit(
    v_profile.family_id, 'user', v_actor, 'CHILD_PROFILE_UPDATED', 'child_profile',
    p_profile,
    jsonb_build_object('name', v_name, 'timezone', v_tz, 'grace', v_grace));

  return jsonb_build_object('profile_id', p_profile, 'name', v_name,
                            'timezone', v_tz,
                            'offline_grace_margin_seconds', v_grace);
end;
$$;

revoke all on function public.rpc_update_child_profile_v1(uuid, text, text, integer)
  from public, anon;
grant execute on function public.rpc_update_child_profile_v1(uuid, text, text, integer)
  to authenticated;

-- Moving a phone between children. Both rows must be in one family: a profile is a person
-- inside a household, and a phone that could be filed under another household's child
-- would be a way to read that household's budget.
create or replace function public.rpc_assign_device_profile_v1(p_device uuid, p_profile uuid)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_actor uuid := public.ensure_user();
  v_device public.devices;
  v_profile public.child_profiles;
begin
  select * into v_device from public.devices where id = p_device for update;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  select * into v_profile from public.child_profiles where id = p_profile;
  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  perform public.require_family_role(v_device.family_id, array['owner', 'parent']);

  if v_profile.family_id <> v_device.family_id then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'device and child profile must be in the same family';
  end if;

  if v_device.child_profile_id = p_profile then
    return jsonb_build_object('device_id', p_device, 'profile_id', p_profile,
                              'changed', false);
  end if;

  update public.devices set child_profile_id = p_profile where id = p_device;

  perform public.append_audit(
    v_device.family_id, 'user', v_actor, 'DEVICE_PROFILE_ASSIGNED', 'device', p_device,
    jsonb_build_object('from', v_device.child_profile_id, 'to', p_profile));

  -- Both figures are now wrong until they are recomputed, and only one of them is the
  -- new child's. The screen that left was still counted where it used to be, so the old
  -- profile would keep showing use no device of hers reported. Each side is recomputed
  -- for its own local day, because the two profiles can be in different zones.
  if v_device.child_profile_id is not null then
    perform public.recompute_shared_budget(
      v_device.child_profile_id,
      (now() at time zone (select p.timezone from public.child_profiles p
                            where p.id = v_device.child_profile_id))::date);
  end if;
  perform public.recompute_shared_budget(
    p_profile, (now() at time zone v_profile.timezone)::date);

  return jsonb_build_object('device_id', p_device, 'profile_id', p_profile,
                            'changed', true);
end;
$$;

revoke all on function public.rpc_assign_device_profile_v1(uuid, uuid) from public, anon;
grant execute on function public.rpc_assign_device_profile_v1(uuid, uuid) to authenticated;

-- ---------------------------------------------------------------------------
-- Row-level security: a profile is household directory, not content
-- ---------------------------------------------------------------------------
alter table public.child_profiles enable row level security;

drop policy if exists child_profiles_read on public.child_profiles;
create policy child_profiles_read on public.child_profiles
  for select to authenticated
  using (public.is_family_member(family_id));

revoke all on public.child_profiles from anon, authenticated;
grant select on public.child_profiles to authenticated;
