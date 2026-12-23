-- Child entities, part two: the two RPCs.
--
--   rpc_delete_child_entity_v1(p_device)              remove one phone row of this family
--   rpc_merge_child_entities_v1(p_source, p_survivor)  fold one phone into another
--
-- Shared contract:
--
--   * parent-only: require_family_role(..., array['owner','parent']), like every other
--     device RPC;
--   * refused across families, and a device of another family answers PT404 like a
--     missing one - "forbidden" would confirm that the id exists;
--   * idempotent: a repeat answers `already` and writes no second audit entry;
--   * exactly one audit entry per real operation, naming actor, source and survivor,
--     appended before any row changes (append_audit writes the family's chain, so an
--     entry the operation rolled back would not survive either);
--   * under split custody, the family's two-of-two authorization (the same gate
--     rpc_revoke_device_v1 uses): deciding that a phone is gone, or that two rows are the
--     same person, is a custody decision. A single-parent household has no second key and
--     is not asked for one.
--
-- What the merge does, and why it moves so little:
--
--   * device_events / archived_device_events are hash-chained per device, and a chain is
--     a claim about what *that device* said. Copying one phone's events under another
--     phone's chain would rewrite the link (prev_hash/entry_hash) of every carried row,
--     which is exactly the rewrite the append-only guards exist to prevent - and the
--     archive's guard is ENABLE ALWAYS, so the copy path would need the purge marker.
--     So the source's events stay with the source. Its row is tombstoned, still readable
--     by a parent, and the aliases say which survivor it became.
--   * usage_buckets are measurements whose Merkle leaf includes the device id
--     (PD_USAGE_BUCKET_LEAF_V1); moving them would invalidate every stored daily root.
--     They stay, and the answer counts them.
--   * policies / revisions / acknowledgements are the published history of that phone.
--     They stay.
--   * commands queued for the source are cancelled: after the tombstone they are
--     undeliverable, and leaving them queued would let a folded-away phone pick up a
--     policy on its next attempt.
--   * child_profile_id: the profile is the child, not the phone. Only when the survivor
--     has none is the source's handed over.
--
-- A delete is the same decision without a survivor: queued commands and pairing material
-- are cancelled, the row is tombstoned and detached. Its records are kept - deleting them
-- would be a rewrite of evidence that the guards refuse (usage_buckets, policy_*,
-- device_apps), and usage_bucket_merkle_roots restricts a device delete anyway - so the
-- audit entry and the answer count what was kept.

begin;

-- ---------------------------------------------------------------------------
-- 1. Helpers
-- ---------------------------------------------------------------------------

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

-- ---------------------------------------------------------------------------
-- 3. rpc_merge_child_entities_v1
-- ---------------------------------------------------------------------------
create or replace function public.rpc_merge_child_entities_v1(
  p_source uuid,
  p_survivor uuid
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_actor uuid := public.ensure_user();
  v_source public.devices;
  v_survivor public.devices;
  v_family uuid;
  v_counts jsonb;
  v_cancelled int := 0;
  v_aliases int := 0;
  v_profile_moved boolean := false;
begin
  if p_source is null or p_survivor is null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'source and survivor are required';
  end if;
  if p_source = p_survivor then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a device cannot be merged into itself';
  end if;

  select d.family_id into v_family from public.devices d where d.id = p_source;
  if v_family is null then
    raise exception using errcode = 'PT404', message = 'NOT_FOUND';
  end if;
  perform public.require_family_role(v_family, array['owner', 'parent']);

  -- Both rows are locked in a fixed order (by id) so two merges in opposite directions
  -- cannot deadlock; the family check on each is what refuses a cross-family pair.
  perform 1 from public.devices d where d.id in (p_source, p_survivor)
   order by d.id for update;

  v_source := public.pd_lock_family_device(p_source, v_family);
  v_survivor := public.pd_lock_family_device(p_survivor, v_family);

  if v_survivor.tombstone_kind is not null then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'the device to keep is itself a tombstone';
  end if;

  -- Idempotent: the source is already a tombstone of exactly this survivor.
  if v_source.tombstone_kind = 'merged' and v_source.merged_into_device_id = p_survivor then
    return jsonb_build_object(
      'source', p_source, 'survivor', p_survivor, 'merged', true, 'already', true,
      'tombstoned_at', v_source.tombstoned_at);
  end if;

  if v_source.tombstone_kind is not null then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = format('the device to fold in is already a %s tombstone', v_source.tombstone_kind);
  end if;

  perform public.pd_require_two_of_two(v_family, 'merge_child_entities', null, p_source, p_survivor::text);

  v_counts := public.pd_device_entity_counts(p_source);

  with stranded as (
    update public.commands
       set state = 'cancelled'
     where device_id = p_source
       and state in ('queued', 'delivered')
    returning 1
  )
  select count(*) into v_cancelled from stranded;

  perform public.append_audit(
    v_family, 'user', v_actor, 'MERGE_CHILD_ENTITIES', 'device', p_source,
    jsonb_build_object(
      'actor', v_actor,
      'source', p_source,
      'survivor', p_survivor,
      'source_nickname', v_source.nickname,
      'survivor_nickname', v_survivor.nickname,
      'install_id', v_source.install_id,
      'key_fingerprint', v_source.key_fingerprint,
      'cancelled_commands', v_cancelled,
      'stayed_with_source', coalesce(v_counts, '{}'::jsonb)));

  -- The identifiers, recorded before the row stops being listed.
  with aliases as (
    insert into public.device_aliases (family_id, device_id, survivor_device_id,
                                       alias_kind, alias_value, created_by)
    select v_family, p_source, p_survivor, k.kind, k.value, v_actor
    from (values
      ('install_id', v_source.install_id),
      ('key_fingerprint', v_source.key_fingerprint),
      ('user_id', v_source.user_id::text),
      ('nickname', v_source.nickname)
    ) as k(kind, value)
    where k.value is not null
    on conflict (device_id, alias_kind, alias_value) do nothing
    returning 1
  )
  select count(*) into v_aliases from aliases;

  -- The child is one person; the phone rows are what duplicated. Only when the survivor
  -- has no profile at all is the source's handed over.
  if v_survivor.child_profile_id is null and v_source.child_profile_id is not null then
    update public.devices
       set child_profile_id = v_source.child_profile_id
     where id = p_survivor;
    v_profile_moved := true;
  end if;

  -- Tombstone the source: detached from its account, refused by every ingest path,
  -- still readable so the audit entry has a target and a parent sees what happened.
  update public.devices
     set user_id = null,
         enrollment_state = 'revoked',
         revoked_at = now(),
         revoked_by = v_actor,
         tombstone_kind = 'merged',
         tombstoned_at = now(),
         tombstoned_by = v_actor,
         merged_into_device_id = p_survivor
   where id = p_source;

  return jsonb_build_object(
    'source', p_source,
    'survivor', p_survivor,
    'merged', true,
    'already', false,
    'aliases', v_aliases,
    'cancelled_commands', v_cancelled,
    'profile_moved', v_profile_moved,
    'stayed_with_source', coalesce(v_counts, '{}'::jsonb));
end;
$$;

revoke all on function public.rpc_merge_child_entities_v1(uuid, uuid) from public, anon;
grant execute on function public.rpc_merge_child_entities_v1(uuid, uuid) to authenticated;

comment on function public.rpc_merge_child_entities_v1(uuid, uuid) is
  'A parent folds one device of this family into another: identifiers are recorded as aliases, queued commands cancelled, and the source is tombstoned so it can never sync again. Its chained events and usage stay with it (a chain cannot be rewritten); one audit entry names actor, source and survivor. Idempotent; parent-only; two-of-two under split custody.';

-- ---------------------------------------------------------------------------
-- 4. The co-signing vocabulary
-- ---------------------------------------------------------------------------
-- Two new actions, added forward rather than by editing the migration that first
-- declared the list.
alter table public.family_authorizations
  drop constraint if exists family_authorizations_action_check;
alter table public.family_authorizations
  add constraint family_authorizations_action_check
  check (action in (
    'add_parent', 'remove_parent', 'demote_parent', 'claim_same_email',
    'device_key_swap', 'device_transfer', 'unenroll', 'rotate_breakglass_seed',
    'revoke_device', 'set_home', 'clear_home', 'set_retention',
    'delete_child_entity', 'merge_child_entities'));

-- The RPC that records approvals validates the same list in its own body. Rebuilt from
-- its live definition (20261215140000) with the two names, so a parent can approve them.
create or replace function public.rpc_authorize_family_action_v1(
  p_family uuid,
  p_action text,
  p_key_fingerprint text,
  p_signature text,
  p_target_user uuid default null,
  p_target_device uuid default null,
  p_target_fingerprint text default null
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_actor uuid := public.ensure_user();
  v_id uuid;
  v_approvals int;
  v_state text;
begin
  perform public.require_family_role(p_family, array['owner', 'parent']);

  if p_action not in ('add_parent', 'remove_parent', 'demote_parent',
                      'claim_same_email', 'device_key_swap', 'device_transfer',
                      'unenroll', 'rotate_breakglass_seed',
                      'revoke_device', 'set_home', 'clear_home', 'set_retention',
                      'delete_child_entity', 'merge_child_entities') then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'unknown family action';
  end if;

  if p_signature is null or length(p_signature) < 32 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'a WebAuthn assertion is required';
  end if;

  if not exists (
    select 1 from public.family_parent_keys k
    where k.family_id = p_family
      and k.user_id = v_actor
      and k.status = 'active'
      and k.key_fingerprint = p_key_fingerprint
  ) then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN',
      detail = 'this key is not an active custody key of the household';
  end if;

  select a.id into v_id
  from public.family_authorizations a
  where a.family_id = p_family
    and a.action = p_action
    and a.state = 'pending'
    and a.expires_at > now()
    and a.target_user is not distinct from p_target_user
    and a.target_device is not distinct from p_target_device
    and a.target_fingerprint is not distinct from p_target_fingerprint
  order by a.created_at
  limit 1
  for update;

  if v_id is null then
    insert into public.family_authorizations (
      family_id, action, target_user, target_device, target_fingerprint, created_by)
    values (p_family, p_action, p_target_user, p_target_device, p_target_fingerprint, v_actor)
    returning id into v_id;
  end if;

  if exists (select 1 from public.family_authorization_approvals ap
              where ap.authorization_id = v_id and ap.user_id = v_actor) then
    raise exception using errcode = 'PT409', message = 'CONFLICT_STATE',
      detail = 'this parent has already approved';
  end if;

  insert into public.family_authorization_approvals (
    authorization_id, family_id, user_id, key_fingerprint, signature)
  values (v_id, p_family, v_actor, p_key_fingerprint, p_signature);

  select count(*) into v_approvals
  from public.family_authorization_approvals ap
  where ap.authorization_id = v_id;

  select a.state into v_state
  from public.family_authorizations a where a.id = v_id;

  if v_approvals >= 2 then
    update public.family_authorizations
       set state = 'approved', approved_at = now()
     where id = v_id and state = 'pending';
    v_state := 'approved';
  end if;

  perform public.append_audit(
    p_family, 'user', v_actor, 'FAMILY_AUTHORIZATION_APPROVED', 'family', p_family,
    jsonb_build_object('action', p_action, 'authorization_id', v_id,
                       'fingerprint', p_key_fingerprint, 'approvals', v_approvals));

  return jsonb_build_object('authorization_id', v_id, 'state', v_state,
                            'approvals', v_approvals);
end;
$$;

commit;
