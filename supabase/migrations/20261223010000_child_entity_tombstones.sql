-- Child entities, part one: the tombstone, the alias register, the closed row.
--
-- A device row could only be archived before this: rpc_revoke_device_v1 sets
-- enrollment_state = 'revoked' and keeps everything. Two everyday situations had no
-- answer - the same handset listed twice after a reinstall, and a phone that is gone for
-- good - so this card adds two audited RPCs (part two):
--
--   rpc_delete_child_entity_v1(p_device)
--   rpc_merge_child_entities_v1(p_source, p_survivor)
--
-- This file is what they stand on and what they leave behind:
--
--   * devices.tombstone_kind - a row that stopped being a phone, and why. 'merged'
--     names the survivor; 'deleted' has none. Everything that names a phone by
--     current_device_id() or pd_require_active_device() refuses it at once, so a
--     tombstone cannot sync, fetch a policy, or pick up a command.
--   * device_aliases - the identifiers a merged row carried, kept against the survivor
--     so "which phone was this?" still has an answer once the row is out of every list.
--   * devices_tombstone_guard - a tombstone is a closed row: it cannot be re-bound to
--     another account, moved to another family, or un-tombstoned. The one exception is
--     a phone re-enrolling (a parent's fresh pairing code), which is the same row
--     coming back to life; that transition clears the tombstone here rather than in
--     rpc_enroll_device_v1, which stays untouched.

begin;

-- ---------------------------------------------------------------------------
-- 1. The tombstone columns
-- ---------------------------------------------------------------------------
alter table public.devices
  add column if not exists tombstone_kind text,
  add column if not exists tombstoned_at timestamptz,
  add column if not exists merged_into_device_id uuid references public.devices(id) on delete set null,
  add column if not exists tombstoned_by uuid references public.users(id) on delete set null;

alter table public.devices
  drop constraint if exists devices_tombstone_kind_check;
alter table public.devices
  add constraint devices_tombstone_kind_check
  check (tombstone_kind is null or tombstone_kind in ('merged', 'deleted'));

comment on column public.devices.tombstone_kind is
  'How this row stopped being a phone: merged (into merged_into_device_id) or deleted. NULL means it is still a row, active or revoked.';
comment on column public.devices.merged_into_device_id is
  'The survivor this row was folded into. Set only while tombstone_kind = merged.';
comment on column public.devices.tombstoned_at is
  'When the row became a tombstone. Cleared if the phone later re-enrolls into the same row.';

create index if not exists devices_merged_into_idx
  on public.devices (merged_into_device_id)
  where merged_into_device_id is not null;

-- ---------------------------------------------------------------------------
-- 2. The alias register
-- ---------------------------------------------------------------------------
-- A merge does not rewrite the source's records (see part two for why), so the row that
-- a parent used to see under one name has to remain findable under the other. The
-- register is readable by the household's parents and written only by the merge RPC.
create table if not exists public.device_aliases (
  id uuid primary key default gen_random_uuid(),
  family_id uuid not null references public.families(id) on delete cascade,
  device_id uuid not null references public.devices(id) on delete cascade,
  survivor_device_id uuid not null references public.devices(id) on delete cascade,
  alias_kind text not null check (alias_kind in
    ('install_id', 'key_fingerprint', 'user_id', 'nickname')),
  alias_value text not null,
  created_at timestamptz not null default now(),
  created_by uuid references public.users(id) on delete set null,
  unique (device_id, alias_kind, alias_value)
);

create index if not exists device_aliases_survivor_idx
  on public.device_aliases (survivor_device_id, created_at desc);
-- The register of what moved. Not a uniqueness authority: the tombstone keeps the
-- source's install_id in `devices`, where the family-scoped unique index still holds.
create index if not exists device_aliases_value_idx
  on public.device_aliases (alias_kind, alias_value);

comment on table public.device_aliases is
  'Identifiers a merged device carried, recorded against the device that survived it. Written only by rpc_merge_child_entities_v1; read by the family''s parents.';

alter table public.device_aliases enable row level security;

drop policy if exists device_aliases_read on public.device_aliases;
create policy device_aliases_read on public.device_aliases
  for select to authenticated
  using (public.has_family_role(family_id, array['owner', 'parent']));

revoke all on public.device_aliases from public, anon, authenticated;
grant select on public.device_aliases to authenticated;

-- ---------------------------------------------------------------------------
-- 3. A tombstone is not a phone any more
-- ---------------------------------------------------------------------------
-- current_device_id() is how every device path names itself, so refusing a tombstone
-- there refuses them all at once (sync, usage, inventory, heartbeat, commands). PT403 is
-- kept so an older client maps it to "this phone is no longer in the family" instead of
-- retrying the batch forever.
create or replace function public.current_device_id()
returns uuid
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select d.id
  from public.devices d
  where d.user_id = (select auth.uid())
    and d.enrollment_state = 'active'
    and d.tombstone_kind is null
  limit 1;
$$;

revoke all on function public.current_device_id() from public, anon;
grant execute on function public.current_device_id() to authenticated;

-- The same refusal for a caller that names a device explicitly. This is the locked check
-- every explicit-device writer goes through, so the tombstone test belongs here rather
-- than in each caller. Rebuilt from its live definition (20261209200000) with the one
-- extra column and branch.
create or replace function public.pd_require_active_device(
  p_device uuid,
  p_exclusive boolean default false
)
returns uuid
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_state text;
  v_deletion text;
  v_tombstone text;
  v_sql text;
begin
  if p_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;

  if p_exclusive then
    v_sql := 'select d.family_id, d.enrollment_state, f.deletion_state, d.tombstone_kind
                from public.devices d
                join public.families f on f.id = d.family_id
               where d.id = $1
               for no key update of d';
  else
    v_sql := 'select d.family_id, d.enrollment_state, f.deletion_state, d.tombstone_kind
                from public.devices d
                join public.families f on f.id = d.family_id
               where d.id = $1
               for share of d';
  end if;

  execute v_sql into v_family, v_state, v_deletion, v_tombstone using p_device;

  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  if v_tombstone is not null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = format('this device was %s and is no longer part of the family', v_tombstone);
  end if;

  if v_state <> 'active' then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = format('device is %s, not active', v_state);
  end if;

  if v_deletion <> 'active' then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'the household is pending deletion';
  end if;

  return v_family;
end;
$$;

revoke all on function public.pd_require_active_device(uuid, boolean)
  from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- 4. The closed row
-- ---------------------------------------------------------------------------
-- Three updates are allowed on a tombstone and nothing else:
--
--   * the survivor's own deletion: merged_into_device_id is ON DELETE SET NULL, and a
--     tombstone may not point at a row that no longer exists;
--   * re-enrollment: a phone adopting the row again through a fresh pairing code. That
--     is a rpc_enroll_device_v1 update - it sets enrollment_state = 'active' and binds an
--     account - and it is the one transition that means the row is a phone again, so the
--     tombstone is cleared here, where the invariant lives. The column that identifies
--     the phone (install_id) and its family are not part of the decision: a deleted
--     phone may also pair to a different household, which is what that RPC already
--     allows for any non-active row.
--   * bookkeeping that does not touch the columns below (last_seen_at and friends).
create or replace function public.pd_guard_device_tombstone()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  if old.tombstone_kind is null then
    return new;
  end if;

  if new.merged_into_device_id is null
     and old.merged_into_device_id is not null
     and not exists (select 1 from public.devices d where d.id = old.merged_into_device_id) then
    return new;
  end if;

  if new.enrollment_state = 'active'
     and new.user_id is not null
     and new.tombstone_kind is not distinct from old.tombstone_kind
     and new.merged_into_device_id is not distinct from old.merged_into_device_id then
    new.tombstone_kind := null;
    new.tombstoned_at := null;
    new.tombstoned_by := null;
    new.merged_into_device_id := null;
    return new;
  end if;

  if new.family_id is not distinct from old.family_id
     and new.user_id is not distinct from old.user_id
     and new.tombstone_kind is not distinct from old.tombstone_kind
     and new.tombstoned_at is not distinct from old.tombstoned_at
     and new.merged_into_device_id is not distinct from old.merged_into_device_id
     and new.install_id is not distinct from old.install_id
     and new.enrollment_state is not distinct from old.enrollment_state then
    return new;
  end if;

  raise exception using errcode = 'PT403', message = 'IMMUTABLE_COLUMNS',
    detail = 'a tombstoned device row cannot be re-bound, un-tombstoned or moved';
end;
$$;

revoke all on function public.pd_guard_device_tombstone()
  from public, anon, authenticated;

drop trigger if exists devices_tombstone_guard on public.devices;
create trigger devices_tombstone_guard
  before update on public.devices
  for each row execute function public.pd_guard_device_tombstone();

commit;
