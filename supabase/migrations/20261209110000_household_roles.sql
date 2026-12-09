-- 88 — household roles: three tiers that mean something, and a family that keeps an owner
--
-- §13.3 / §21: a household has adults with different jobs. `family_memberships` has
-- carried the three names since the first migration, and every row behaved like the same
-- person: `is_family_member()` — the function behind every table policy — asked only
-- whether the caller was *a* member, so a viewer could read the diary straight from
-- PostgREST, and a membership that had lapsed kept working because nothing looked at a
-- date.
--
-- Three things change here, and each is enforced by the database rather than by a page:
--
--   1. A membership can expire. `expires_at` is checked by the same three helpers RLS
--      already uses, so a lapsed caregiver is a stranger everywhere at once — no job has
--      to sweep them out, and no page can forget to.
--   2. The diary, the archive, the audit chain and the restore material are `owner` and
--      `parent` only, at the table. The portal already refuses a viewer at the RPC; this
--      closes the other door, the one where a viewer holds a valid JWT and speaks
--      PostgREST directly.
--   3. A family always keeps one active owner. Demoting, suspending or removing the last
--      one raises, and an owner cannot be given an expiry, so the last owner cannot lapse
--      by the clock either.
--
-- Role management is an RPC, not a table write: clients hold no write grant anywhere
-- (§17.2), and every change lands in the family's audit chain.

-- ---------------------------------------------------------------------------
-- A membership can end by itself
-- ---------------------------------------------------------------------------
alter table public.family_memberships
  add column if not exists expires_at timestamptz;

comment on column public.family_memberships.expires_at is
  'When this adult''s access ends. NULL means it does not. Owners never expire: a family '
  'must keep an owner, and one that lapses with the clock cannot be re-admitted by RLS.';

alter table public.family_memberships
  drop constraint if exists family_memberships_owner_never_expires;
alter table public.family_memberships
  add constraint family_memberships_owner_never_expires
  check (role <> 'owner' or expires_at is null);

create index if not exists family_memberships_live_idx
  on public.family_memberships (family_id, role)
  where status = 'active';

-- ---------------------------------------------------------------------------
-- The three helpers every policy already asks
--
-- Replaced in place: `devices_read`, `usage_buckets_read` and the rest call these by name,
-- so an expiry that is honoured here is honoured by every policy that exists and every one
-- added later. The old bodies are dropped rather than overloaded.
-- ---------------------------------------------------------------------------
create or replace function public.is_family_member(target_family uuid)
returns boolean
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select exists (
    select 1
    from public.family_memberships m
    where m.family_id = target_family
      and m.user_id = (select auth.uid())
      and m.status = 'active'
      and (m.expires_at is null or m.expires_at > now())
  );
$$;

create or replace function public.has_family_role(target_family uuid, allowed text[])
returns boolean
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select exists (
    select 1
    from public.family_memberships m
    where m.family_id = target_family
      and m.user_id = (select auth.uid())
      and m.status = 'active'
      and (m.expires_at is null or m.expires_at > now())
      and m.role = any (allowed)
  );
$$;

-- The caller's own role in a family, or NULL. Used by the portal to draw the right page and
-- by the RPCs below to tell "no such family" from "not allowed".
create or replace function public.family_role_of(target_family uuid)
returns text
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select m.role
  from public.family_memberships m
  where m.family_id = target_family
    and m.user_id = (select auth.uid())
    and m.status = 'active'
    and (m.expires_at is null or m.expires_at > now())
  limit 1;
$$;

create or replace function public.require_family_role(target_family uuid, allowed text[])
returns text
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_role text;
  v_lapsed boolean;
begin
  select m.role, (m.expires_at is not null and m.expires_at <= now())
    into v_role, v_lapsed
  from public.family_memberships m
  where m.family_id = target_family
    and m.user_id = (select auth.uid())
    and m.status = 'active';

  if v_role is null then
    -- not a member: do not confirm that the family exists
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  if v_lapsed then
    -- They know the family exists — they were in it. What ended is their access.
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'membership has expired';
  end if;

  if not (v_role = any (allowed)) then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'requires one of: ' || array_to_string(allowed, ',');
  end if;

  return v_role;
end;
$$;

revoke all on function public.family_role_of(uuid) from public, anon;
grant execute on function public.family_role_of(uuid) to authenticated;

-- ---------------------------------------------------------------------------
-- The last owner cannot be closed out
--
-- Enforced on UPDATE only: a family being deleted deletes its memberships through the
-- family's cascade, and that is not a lockout — it is the end of the household, which the
-- deletion job has already declared in `app.family_deletion`.
-- ---------------------------------------------------------------------------
create or replace function public.pd_guard_last_owner()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  -- Did this row cease to be an active owner?
  if not (old.role = 'owner' and old.status = 'active') then
    return new;
  end if;
  if new.role = 'owner' and new.status = 'active' then
    return new;
  end if;

  if exists (
    select 1
    from public.family_memberships m
    where m.family_id = old.family_id
      and m.id <> old.id
      and m.role = 'owner'
      and m.status = 'active'
  ) then
    return new;
  end if;

  raise exception using errcode = 'PT409', message = 'LAST_OWNER',
    detail = 'a family must keep one active owner';
end;
$$;

drop trigger if exists family_memberships_last_owner on public.family_memberships;
create trigger family_memberships_last_owner
  before update on public.family_memberships
  for each row execute function public.pd_guard_last_owner();

-- ---------------------------------------------------------------------------
-- Class D is not a viewer's to read
--
-- "Limit summary" is the usage figure and the rules behind it. The diary, the archived
-- diary, the search vectors over it, the audit chain, the restore codes and the backup
-- registry are what the plan calls Class D: hard denial, not a hidden link.
--
-- Each policy keeps the device's own path (`device_id = current_device_id()`) exactly as
-- it was — a phone reads its own diary to render the child's view.
-- ---------------------------------------------------------------------------
drop policy if exists device_events_read on public.device_events;
create policy device_events_read on public.device_events
  for select to authenticated
  using (public.has_family_role(family_id, array['owner', 'parent'])
         or device_id = public.current_device_id());

drop policy if exists archived_device_events_read on public.archived_device_events;
create policy archived_device_events_read on public.archived_device_events
  for select to authenticated
  using (public.has_family_role(family_id, array['owner', 'parent'])
         or device_id = public.current_device_id());

drop policy if exists event_embeddings_parent_read on public.event_embeddings;
create policy event_embeddings_parent_read on public.event_embeddings
  for select to authenticated
  using (exists (
    select 1
    from public.device_events e
    join public.devices d on d.id = e.device_id
    where e.id = event_embeddings.event_row_id
      and public.has_family_role(d.family_id, array['owner', 'parent'])));

drop policy if exists audit_log_read on public.audit_log;
create policy audit_log_read on public.audit_log
  for select to authenticated
  using (public.has_family_role(family_id, array['owner', 'parent']));

drop policy if exists restore_authorizations_parent_read on public.restore_authorizations;
create policy restore_authorizations_parent_read on public.restore_authorizations
  for select to authenticated
  using (public.has_family_role(family_id, array['owner', 'parent']));

drop policy if exists backups_family_read on public.backups;
create policy backups_family_read on public.backups
  for select to authenticated
  using (exists (
    select 1 from public.devices d
    where d.id = device_id
      and public.has_family_role(d.family_id, array['owner', 'parent'])));

-- ---------------------------------------------------------------------------
-- Who is in this household
-- ---------------------------------------------------------------------------
create or replace function public.rpc_list_members_v1(p_family uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_me uuid := (select auth.uid());
  v_rows jsonb;
begin
  perform public.require_family_role(p_family, array['owner', 'parent', 'viewer']);

  select coalesce(jsonb_agg(jsonb_build_object(
           'user_id', m.user_id,
           'display_name', coalesce(nullif(u.display_name, ''), 'A parent'),
           'role', m.role,
           'status', m.status,
           'expires_at', m.expires_at,
           'accepted_at', m.accepted_at,
           'created_at', m.created_at,
           'is_self', m.user_id = v_me
         ) order by
           case m.role when 'owner' then 0 when 'parent' then 1 else 2 end,
           u.display_name), '[]'::jsonb)
    into v_rows
  from public.family_memberships m
  join public.users u on u.id = m.user_id
  where m.family_id = p_family
    and m.status <> 'removed';

  return jsonb_build_object('members', v_rows);
end;
$$;

revoke all on function public.rpc_list_members_v1(uuid) from public, anon;
grant execute on function public.rpc_list_members_v1(uuid) to authenticated;

-- ---------------------------------------------------------------------------
-- Changing a role
--
-- Owner-only, because the matrix puts role management in the owner tier. An owner may hand
-- out ownership (a household with two equal parents is the common case), but the trigger
-- above refuses the update that would leave nobody.
-- ---------------------------------------------------------------------------
create or replace function public.rpc_set_member_role_v1(
  p_family uuid,
  p_user uuid,
  p_role text,
  p_expires_at timestamptz default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_actor uuid := public.ensure_user();
  v_target public.family_memberships;
begin
  perform public.require_family_role(p_family, array['owner']);

  if p_role not in ('owner', 'parent', 'viewer') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'role must be owner, parent or viewer';
  end if;

  if p_role = 'owner' and p_expires_at is not null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'an owner cannot be given an expiry';
  end if;

  if p_expires_at is not null and p_expires_at <= now() then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'expiry must be in the future';
  end if;

  select * into v_target
  from public.family_memberships
  where family_id = p_family and user_id = p_user
  for update;

  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  if v_target.status <> 'active' then
    raise exception using errcode = 'PT409', message = 'NOT_ACTIVE',
      detail = 'this person is not an active member';
  end if;

  if v_target.role = p_role and v_target.expires_at is not distinct from p_expires_at then
    return jsonb_build_object('user_id', p_user, 'role', p_role,
                              'expires_at', p_expires_at, 'changed', false);
  end if;

  update public.family_memberships
     set role = p_role, expires_at = p_expires_at
   where id = v_target.id;

  perform public.append_audit(
    p_family, 'user', v_actor, 'MEMBER_ROLE_CHANGED', 'user', p_user,
    jsonb_build_object('from', v_target.role, 'to', p_role, 'expires_at', p_expires_at));

  return jsonb_build_object('user_id', p_user, 'role', p_role,
                            'expires_at', p_expires_at, 'changed', true);
end;
$$;

revoke all on function public.rpc_set_member_role_v1(uuid, uuid, text, timestamptz)
  from public, anon;
grant execute on function public.rpc_set_member_role_v1(uuid, uuid, text, timestamptz)
  to authenticated;

-- ---------------------------------------------------------------------------
-- Leaving, and being removed
--
-- A membership is closed, never deleted: the diary keeps saying who could read it. Anyone
-- may end their own access; ending someone else's is an owner's decision. Either way the
-- last-owner trigger has the final word.
-- ---------------------------------------------------------------------------
create or replace function public.rpc_remove_member_v1(p_family uuid, p_user uuid)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_actor uuid := public.ensure_user();
  v_leaving boolean := p_user = v_actor;
begin
  if v_leaving then
    perform public.require_family_role(p_family, array['owner', 'parent', 'viewer']);
  else
    perform public.require_family_role(p_family, array['owner']);
  end if;

  update public.family_memberships
     set status = 'removed', expires_at = null
   where family_id = p_family
     and user_id = p_user
     and status <> 'removed';

  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  perform public.append_audit(
    p_family, 'user', v_actor,
    case when v_leaving then 'MEMBER_LEFT' else 'MEMBER_REMOVED' end,
    'user', p_user, '{}'::jsonb);

  return jsonb_build_object('user_id', p_user, 'removed', true);
end;
$$;

revoke all on function public.rpc_remove_member_v1(uuid, uuid) from public, anon;
grant execute on function public.rpc_remove_member_v1(uuid, uuid) to authenticated;
