-- Child entities: removing one phone row of a family, and refusing a tombstone.
--
--   rpc_delete_child_entity_v1(p_device)   remove one phone row of this family
--
-- The merge half of this card (rpc_merge_child_entities_v1, the tombstone
-- columns, device_aliases, pd_guard_device_tombstone) landed through a sibling
-- card first - see 20261223120000_discontinuous_device_merge.sql and
-- 20261223140000_merge_review_fixes.sql. This file is the delta that is still
-- missing on top of it, and it deliberately does not restate what those
-- migrations already own:
--
--   * the two device resolvers refuse a tombstone. A merged or deleted row is
--     already 'revoked' and unbound, so this is belt and braces: it makes the
--     refusal a property of the row's tombstone rather than of whichever
--     enrollment_state a future writer leaves behind.
--   * a delete: parent-only, PT404 across families, idempotent, two-of-two under
--     split custody, one audit entry naming the actor and the source, written
--     before any row changes.
--
-- A delete keeps the row's records (device_events are hash-chained, usage buckets
-- have Merkle roots, and the guards refuse to erase either), so the audit entry and
-- the answer count what was kept. What goes is what could bring the row back or
-- reach it: pairing material, recovery/restore authorizations, push endpoints,
-- queued commands. The row becomes a detached tombstone that every ingest path
-- refuses, and it is never removed - audit entries name it and
-- usage_bucket_merkle_roots restrict a device delete anyway.

begin;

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

-- One device row of one family, locked, or PT404. FOR UPDATE conflicts with the share
-- lock a sync holds and the no-key-update a writer takes, so a merge cannot interleave
-- with an envelope that is already ingesting for the source.
create or replace function public.pd_lock_family_device(
  p_device uuid,
  p_family uuid
)
returns public.devices
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device public.devices;
begin
  select * into v_device
  from public.devices d
  where d.id = p_device
  for update;

  if not found then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  -- A row of another household is answered exactly as a missing one: saying
  -- "forbidden" would confirm that this device id exists somewhere.
  if v_device.family_id <> p_family then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  return v_device;
end;
$$;

revoke all on function public.pd_lock_family_device(uuid, uuid)
  from public, anon, authenticated;

comment on function public.pd_lock_family_device(uuid, uuid) is
  'Internal. The device row, locked and scoped to one family, or PT404 - the same answer for another household''s row as for a missing one.';

-- The counts an audit entry carries, read while the rows still exist.
create or replace function public.pd_device_entity_counts(p_device uuid)
returns jsonb
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select jsonb_build_object(
    'events_live', (select count(*) from public.device_events e where e.device_id = p_device),
    'events_archived', (select count(*) from public.archived_device_events a where a.device_id = p_device),
    'usage_buckets', (select count(*) from public.usage_buckets u where u.device_id = p_device),
    'merkle_roots', (select count(*) from public.usage_bucket_merkle_roots r where r.device_id = p_device),
    'apps', (select count(*) from public.device_apps a where a.device_id = p_device),
    'policies', (select count(*) from public.policies p where p.device_id = p_device),
    'commands_queued', (select count(*) from public.commands c
                         where c.device_id = p_device and c.state in ('queued', 'delivered')),
    'attestations', (select count(*) from public.device_attestations a where a.device_id = p_device),
    'breakglass_keys', (select count(*) from public.device_breakglass_keys k where k.device_id = p_device));
$$;

revoke all on function public.pd_device_entity_counts(uuid)
  from public, anon, authenticated;

comment on function public.pd_device_entity_counts(uuid) is
  'Internal. What one device row owns, counted before a delete or merge so the audit entry and the answer are honest about what was removed and what was kept.';

-- ---------------------------------------------------------------------------
-- 2. rpc_delete_child_entity_v1
-- ---------------------------------------------------------------------------
create or replace function public.rpc_delete_child_entity_v1(p_device uuid)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_actor uuid := public.ensure_user();
  v_device public.devices;
  v_counts jsonb;
  v_cancelled int := 0;
  v_family uuid;
  v_pairing_sessions int := 0;
begin
  select d.family_id into v_family from public.devices d where d.id = p_device;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;

  perform public.require_family_role(v_family, array['owner', 'parent']);

  v_device := public.pd_lock_family_device(p_device, v_family);

  -- Idempotent: the same request again is a no-op with the same answer.
  if v_device.tombstone_kind = 'deleted' then
    return jsonb_build_object(
      'device_id', p_device, 'deleted', true, 'already', true,
      'tombstoned_at', v_device.tombstoned_at);
  end if;

  if v_device.tombstone_kind = 'merged' then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'this device was merged into another one; delete the survivor instead';
  end if;

  perform public.pd_require_two_of_two(v_family, 'delete_child_entity', null, p_device);

  v_counts := public.pd_device_entity_counts(p_device);

  with stranded as (
    update public.commands
       set state = 'cancelled'
     where device_id = p_device
       and state in ('queued', 'delivered')
    returning 1
  )
  select count(*) into v_cancelled from stranded;

  perform public.append_audit(
    v_family, 'user', v_actor, 'DELETE_CHILD_ENTITY', 'device', p_device,
    jsonb_build_object(
      'actor', v_actor,
      'source', p_device,
      'survivor', null,
      'nickname', v_device.nickname,
      'install_id', v_device.install_id,
      'cancelled_commands', v_cancelled,
      'kept', coalesce(v_counts, '{}'::jsonb)));

  -- Pairing and recovery material that could adopt or re-open this row goes. The
  -- device's account is not deleted (it is a user row the family may still need); the
  -- tombstone unbinds it.
  with sessions as (
    delete from public.enrollment_sessions
     where device_id = p_device
    returning 1
  )
  select count(*) into v_pairing_sessions from sessions;

  delete from public.device_recovery_authorizations where device_id = p_device;
  delete from public.restore_authorizations where device_id = p_device;
  delete from public.push_endpoints where device_id = p_device;

  -- The row stays: audit entries name it, and the tables that restrict a delete
  -- (usage_bucket_merkle_roots) hang off it. A tombstone refuses every ingest path and
  -- is unbound from its account.
  update public.devices
     set user_id = null,
         enrollment_state = 'wiped',
         tombstone_kind = 'deleted',
         tombstoned_at = now(),
         tombstoned_by = v_actor,
         merged_into_device_id = null
   where id = p_device;

  return jsonb_build_object(
    'device_id', p_device,
    'deleted', true,
    'already', false,
    'cancelled_commands', v_cancelled,
    'cancelled_pairing_sessions', v_pairing_sessions,
    'kept', coalesce(v_counts, '{}'::jsonb));
end;
$$;

revoke all on function public.rpc_delete_child_entity_v1(uuid) from public, anon;
grant execute on function public.rpc_delete_child_entity_v1(uuid) to authenticated;

comment on function public.rpc_delete_child_entity_v1(uuid) is
  'A parent removes one device of this family: queued commands and pairing material are cancelled, the row becomes a detached tombstone refused by every ingest path, and one audit entry records what was kept. Idempotent; parent-only; two-of-two under split custody.';

commit;
