-- 69 - child entities: deleting a phone row, and merging one into another
--
-- pgTAP: run with `supabase test db` (or ./tools/migrate/run.sh)
--
-- The two RPCs are one card because they are one decision: a phone row stops being a
-- phone. What this file asks, in order:
--
--   * a merge records aliases, cancels what was queued, writes exactly one audit entry
--     naming actor/source/survivor, and a retry writes nothing;
--   * the survivor keeps working: its usage still reads back through its own RPC;
--   * the source can no longer sync: its row is a tombstone and the ingest path refuses
--     it even while its old account still holds a session;
--   * a delete is idempotent too, and neither operation can be applied to the other's
--     tombstone;
--   * both refuse a device of another family with PT404 (never "forbidden", which would
--     confirm the id exists), and a viewer;
--   * under split custody they need two-of-two, and the approved authorization is what
--     lets them through.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(24);

grant usage on schema extensions to authenticated;

-- ---------------------------------------------------------------------------
-- fixtures
-- ---------------------------------------------------------------------------
insert into auth.users (id, email, email_confirmed_at) values
  ('e1000000-0000-0000-0000-000000000001', 'ce-owner@example.test', now()),
  ('e1000000-0000-0000-0000-000000000002', 'ce-source@device.test', null),
  ('e1000000-0000-0000-0000-000000000003', 'ce-survivor@device.test', null),
  ('e1000000-0000-0000-0000-000000000004', 'ce-stranger@example.test', now()),
  ('e1000000-0000-0000-0000-000000000005', 'ce-coparent@example.test', now()),
  ('e1000000-0000-0000-0000-000000000006', 'ce-viewer@example.test', now()),
  ('e1000000-0000-0000-0000-000000000007', 'ce-gone@device.test', null);
insert into public.users (id, display_name)
select id, 'ce fixture' from auth.users where id::text like 'e1000000-%';

insert into public.families (id, name, created_by, timezone) values
  ('e2000000-0000-0000-0000-00000000000a', 'Child Entity House',
   'e1000000-0000-0000-0000-000000000001', 'UTC'),
  ('e2000000-0000-0000-0000-00000000000b', 'Other House',
   'e1000000-0000-0000-0000-000000000004', 'UTC'),
  ('e2000000-0000-0000-0000-00000000000c', 'Split Custody House',
   'e1000000-0000-0000-0000-000000000001', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('e2000000-0000-0000-0000-00000000000a', 'e1000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('e2000000-0000-0000-0000-00000000000a', 'e1000000-0000-0000-0000-000000000006', 'viewer', 'active'),
  ('e2000000-0000-0000-0000-00000000000b', 'e1000000-0000-0000-0000-000000000004', 'owner', 'active'),
  ('e2000000-0000-0000-0000-00000000000c', 'e1000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('e2000000-0000-0000-0000-00000000000c', 'e1000000-0000-0000-0000-000000000005', 'parent', 'active');

insert into public.devices (
  id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state, install_id)
values
  ('e3000000-0000-0000-0000-000000000001', 'e2000000-0000-0000-0000-00000000000a',
   'e1000000-0000-0000-0000-000000000002', 'Duplicate phone', 'key-ce-1', 'fp-ce-0000000000001',
   'active', 'install-ce-source-1'),
  ('e3000000-0000-0000-0000-000000000002', 'e2000000-0000-0000-0000-00000000000a',
   'e1000000-0000-0000-0000-000000000003', 'Real phone', 'key-ce-2', 'fp-ce-0000000000002',
   'active', 'install-ce-survivor-2'),
  ('e3000000-0000-0000-0000-000000000003', 'e2000000-0000-0000-0000-00000000000a',
   'e1000000-0000-0000-0000-000000000007', 'Phone to delete', 'key-ce-3', 'fp-ce-0000000000003',
   'active', 'install-ce-gone-3'),
  ('e3000000-0000-0000-0000-000000000004', 'e2000000-0000-0000-0000-00000000000b',
   'e1000000-0000-0000-0000-000000000004', 'Other house phone', 'key-ce-4', 'fp-ce-0000000000004',
   'active', 'install-ce-other-4'),
  ('e3000000-0000-0000-0000-000000000005', 'e2000000-0000-0000-0000-00000000000c',
   null, 'Custody phone A', 'key-ce-5', 'fp-ce-0000000000005',
   'active', 'install-ce-custody-5'),
  ('e3000000-0000-0000-0000-000000000006', 'e2000000-0000-0000-0000-00000000000c',
   null, 'Custody phone B', 'key-ce-6', 'fp-ce-0000000000006',
   'active', 'install-ce-custody-6');

-- What the survivor has already measured: a merge must not disturb it.
-- Backdated past the 24-hour window: rpc_device_usage_v1 reports since-pairing for a
-- phone paired today and clamps the answer to the seconds elapsed, so a fresh row
-- would read 0 no matter what was measured.
insert into public.usage_buckets (
  family_id, device_id, local_date, timezone, package_name, category,
  foreground_seconds, source, completeness)
values ('e2000000-0000-0000-0000-00000000000a', 'e3000000-0000-0000-0000-000000000002',
        (now() at time zone 'UTC')::date, 'UTC', 'com.example.kept', 'other',
        60, 'usage_stats', 'complete');
update public.devices
   set created_at = now() - interval '2 days'
 where id = 'e3000000-0000-0000-0000-000000000002';

-- A queued command for the source: undeliverable once the row is folded away.
insert into public.commands (family_id, device_id, kind, expires_at, state)
values ('e2000000-0000-0000-0000-00000000000a', 'e3000000-0000-0000-0000-000000000001',
        'pause', now() + interval '1 hour', 'queued');

-- Split custody: two keys from two parents, which is the one-way latch.
insert into public.family_parent_keys (family_id, user_id, key_fingerprint, public_key_pem)
values
  ('e2000000-0000-0000-0000-00000000000c', 'e1000000-0000-0000-0000-000000000001',
   'fp-ce-parent-a', 'pem-ce-parent-a'),
  ('e2000000-0000-0000-0000-00000000000c', 'e1000000-0000-0000-0000-000000000005',
   'fp-ce-parent-b', 'pem-ce-parent-b');

-- ---------------------------------------------------------------------------
-- §1 a merge: aliases, cancelled commands, one audit entry
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims =
  '{"sub":"e1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  (public.rpc_merge_child_entities_v1(
     'e3000000-0000-0000-0000-000000000001', 'e3000000-0000-0000-0000-000000000002')
   ->> 'merged'),
  'true', 'a parent folds one phone into another');

select extensions.is(
  (select d.tombstone_kind from public.devices d
    where d.id = 'e3000000-0000-0000-0000-000000000001'),
  'merged', 'the source is a tombstone, not a silently dropped row');

select extensions.is(
  (select d.merged_into_device_id from public.devices d
    where d.id = 'e3000000-0000-0000-0000-000000000001'),
  'e3000000-0000-0000-0000-000000000002'::uuid, 'and it names the survivor it was folded into');

select extensions.is(
  (select count(*)::int from public.device_aliases a
    where a.device_id = 'e3000000-0000-0000-0000-000000000001'
      and a.survivor_device_id = 'e3000000-0000-0000-0000-000000000002'
      and a.alias_kind = 'install_id'
      and a.alias_value = 'install-ce-source-1'),
  1, 'its install id is recorded as an alias of the survivor');

select extensions.is(
  (select c.state from public.commands c
    where c.device_id = 'e3000000-0000-0000-0000-000000000001'),
  'cancelled', 'a command queued for the source is cancelled, not left deliverable');

select extensions.is(
  (select count(*)::int from public.audit_log l where l.action = 'MERGE_CHILD_ENTITIES'),
  1, 'exactly one audit entry is written');

select extensions.is(
  (select (l.detail ->> 'actor') || '|' || (l.detail ->> 'source') || '|' || (l.detail ->> 'survivor')
     from public.audit_log l where l.action = 'MERGE_CHILD_ENTITIES'),
  'e1000000-0000-0000-0000-000000000001|e3000000-0000-0000-0000-000000000001|e3000000-0000-0000-0000-000000000002',
  'naming the actor, the source and the survivor');

select extensions.is(
  (public.rpc_merge_child_entities_v1(
     'e3000000-0000-0000-0000-000000000001', 'e3000000-0000-0000-0000-000000000002')
   ->> 'already'),
  'true', 'a retry is idempotent: the same request answers already');

select extensions.is(
  (select count(*)::int from public.audit_log l where l.action = 'MERGE_CHILD_ENTITIES'),
  1, 'and writes no second audit entry');

-- ---------------------------------------------------------------------------
-- §2 the survivor keeps working, the source cannot sync
-- ---------------------------------------------------------------------------
select extensions.is(
  (public.rpc_device_usage_v1('e3000000-0000-0000-0000-000000000002') ->> 'seconds')::bigint,
  60::bigint, 'the survivor''s usage reads back complete after the merge');

-- The source's old account still holds a session; the tombstone is what refuses it.
set local request.jwt.claims =
  '{"sub":"e1000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.is(
  public.current_device_id(), null::uuid,
  'a tombstoned row is not a device any more: the caller resolves to nothing');

select extensions.throws_ok(
  $$select public.rpc_ingest_events_v1('[]'::jsonb)$$,
  'PT403', null,
  'so the sync path refuses it (PT403, not a retry)');

-- ---------------------------------------------------------------------------
-- §3 a delete: idempotent, audited, and not the same tombstone
-- ---------------------------------------------------------------------------
set local request.jwt.claims =
  '{"sub":"e1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  (public.rpc_delete_child_entity_v1('e3000000-0000-0000-0000-000000000003') ->> 'deleted'),
  'true', 'a parent deletes one phone row');

select extensions.is(
  (select d.tombstone_kind || '|' || d.enrollment_state from public.devices d
    where d.id = 'e3000000-0000-0000-0000-000000000003'),
  'deleted|wiped', 'the row is a deleted tombstone, detached from its account');

select extensions.is(
  (public.rpc_delete_child_entity_v1('e3000000-0000-0000-0000-000000000003') ->> 'already'),
  'true', 'a retry is idempotent');

select extensions.is(
  (select count(*)::int from public.audit_log l where l.action = 'DELETE_CHILD_ENTITY'),
  1, 'with exactly one audit entry for the delete');

select extensions.throws_ok(
  $$select public.rpc_merge_child_entities_v1(
      'e3000000-0000-0000-0000-000000000003', 'e3000000-0000-0000-0000-000000000002')$$,
  'PT409', null,
  'a deleted row cannot be merged afterwards');

select extensions.throws_ok(
  $$select public.rpc_delete_child_entity_v1('e3000000-0000-0000-0000-000000000001')$$,
  'PT409', null,
  'and a merged row cannot be deleted from under its survivor');

-- ---------------------------------------------------------------------------
-- §4 another family, and a viewer
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$select public.rpc_merge_child_entities_v1(
      'e3000000-0000-0000-0000-000000000004', 'e3000000-0000-0000-0000-000000000002')$$,
  'PT404', null,
  'a device of another family is answered like a missing one (PT404, never forbidden)');

select extensions.throws_ok(
  $$select public.rpc_delete_child_entity_v1('e3000000-0000-0000-0000-000000000004')$$,
  'PT404', null,
  'and a delete refuses it the same way');

set local request.jwt.claims =
  '{"sub":"e1000000-0000-0000-0000-000000000006","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_delete_child_entity_v1('e3000000-0000-0000-0000-000000000002')$$,
  'PT403', null,
  'a viewer of the family cannot delete a phone');

-- ---------------------------------------------------------------------------
-- §5 split custody needs two-of-two, and the authorization is what permits it
-- ---------------------------------------------------------------------------
set local request.jwt.claims =
  '{"sub":"e1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_merge_child_entities_v1(
      'e3000000-0000-0000-0000-000000000005', 'e3000000-0000-0000-0000-000000000006')$$,
  'PT403', 'SECOND_PARENT_REQUIRED',
  'under split custody one parent''s session is not enough');

reset role;

insert into public.family_authorizations (
  family_id, action, target_device, target_fingerprint, state, approved_at, created_by)
values ('e2000000-0000-0000-0000-00000000000c', 'merge_child_entities',
        'e3000000-0000-0000-0000-000000000005', 'e3000000-0000-0000-0000-000000000006',
        'approved', now(), 'e1000000-0000-0000-0000-000000000001')
on conflict do nothing;

-- `approved` is a claim the row makes about itself; pd_take_two_of_two checks the claim
-- against two distinct parents, each signing with an active custody key of this family.
-- The approvals are inserted directly (the RPC that records them checks a WebAuthn
-- assertion, which this transaction cannot produce), with a signature long enough to
-- satisfy the table's own minimum.
insert into public.family_authorization_approvals (
  authorization_id, family_id, user_id, key_fingerprint, signature)
select a.id, a.family_id, approver.user_id, approver.fp, repeat('s', 64)
from public.family_authorizations a
cross join (values
  ('e1000000-0000-0000-0000-000000000001'::uuid, 'fp-ce-parent-a'),
  ('e1000000-0000-0000-0000-000000000005'::uuid, 'fp-ce-parent-b')
) as approver(user_id, fp)
where a.family_id = 'e2000000-0000-0000-0000-00000000000c'
  and a.action = 'merge_child_entities'
  and a.target_device = 'e3000000-0000-0000-0000-000000000005'
on conflict do nothing;

set local role authenticated;

select extensions.is(
  (public.rpc_merge_child_entities_v1(
     'e3000000-0000-0000-0000-000000000005', 'e3000000-0000-0000-0000-000000000006')
   ->> 'merged'),
  'true', 'and both parents'' approval lets it through');

-- The row itself is not readable by an ordinary parent role (the table grants nothing
-- to authenticated), so the consumed state is read as the owner - the same connection
-- the harness inserted the authorization with.
reset role;

select extensions.is(
  (select a.state from public.family_authorizations a
    where a.target_device = 'e3000000-0000-0000-0000-000000000005'),
  'consumed', 'the authorization is consumed, not left reusable');

select * from extensions.finish();

rollback;
