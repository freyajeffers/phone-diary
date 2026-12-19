-- 61 — household roles: three tiers that the database, not a page, enforces
-- pgTAP: run with `supabase test db`
--
-- The card asks for owner / parent / viewer. `family_memberships` has carried those
-- names since the first migration, but every policy asked only "is she a member?", so a
-- viewer held the same key to the diary as an owner and nothing looked at an expiry date.
-- These assertions pin the three properties the migration claims:
--
--   1. a viewer reads no Class D row through PostgREST, while a parent and the phone
--      itself still do (the direct-table door, not the RPC that already refused her);
--   2. a lapsed membership stops working the moment it lapses, in every policy at once;
--   3. a family cannot be left without an active owner — not by demotion, not by
--      removal, not by the clock.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.no_plan();

-- ---------------------------------------------------------------------------
-- Fixtures: one household with an owner, a parent and a viewer, and a second
-- household that has exactly one owner so the last-owner guard has something to
-- protect.
-- ---------------------------------------------------------------------------
insert into auth.users (id, email) values
  ('a1000000-0000-0000-0000-000000000001', 'owner@example.test'),
  ('a1000000-0000-0000-0000-000000000002', 'parent@example.test'),
  ('a1000000-0000-0000-0000-000000000003', 'viewer@example.test'),
  ('a1000000-0000-0000-0000-000000000004', 'lapsed@example.test'),
  ('a1000000-0000-0000-0000-000000000005', 'solo@example.test'),
  ('a1000000-0000-0000-0000-000000000006', 'phone@example.test');

insert into public.users (id, display_name) values
  ('a1000000-0000-0000-0000-000000000001', 'Ada Owner'),
  ('a1000000-0000-0000-0000-000000000002', 'Pat Parent'),
  ('a1000000-0000-0000-0000-000000000003', 'Vic Viewer'),
  ('a1000000-0000-0000-0000-000000000004', 'Lee Lapsed'),
  ('a1000000-0000-0000-0000-000000000005', 'Sol O'),
  ('a1000000-0000-0000-0000-000000000006', 'Role phone');

insert into public.families (id, name, created_by) values
  ('a2000000-0000-0000-0000-000000000001', 'Role household',
   'a1000000-0000-0000-0000-000000000001'),
  ('a2000000-0000-0000-0000-000000000002', 'Solo household',
   'a1000000-0000-0000-0000-000000000005');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('a2000000-0000-0000-0000-000000000001', 'a1000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('a2000000-0000-0000-0000-000000000001', 'a1000000-0000-0000-0000-000000000002', 'parent', 'active'),
  ('a2000000-0000-0000-0000-000000000001', 'a1000000-0000-0000-0000-000000000003', 'viewer', 'active'),
  ('a2000000-0000-0000-0000-000000000001', 'a1000000-0000-0000-0000-000000000004', 'viewer', 'active'),
  ('a2000000-0000-0000-0000-000000000002', 'a1000000-0000-0000-0000-000000000005', 'owner', 'active');

-- The lapsed adult was in this household until an hour ago.
update public.family_memberships
   set expires_at = now() - interval '1 hour'
 where family_id = 'a2000000-0000-0000-0000-000000000001'
   and user_id = 'a1000000-0000-0000-0000-000000000004';

insert into public.devices
  (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values
  ('a3000000-0000-0000-0000-000000000001', 'a2000000-0000-0000-0000-000000000001',
   'a1000000-0000-0000-0000-000000000006', 'Role phone', 'key-a', 'fp-a', 'active');

insert into public.device_events
  (family_id, device_id, event_id, event_type, observed_at, recorded_at, payload,
   retention_expires_at)
values
  ('a2000000-0000-0000-0000-000000000001', 'a3000000-0000-0000-0000-000000000001',
   'a4000000-0000-0000-0000-000000000001', 'APP_FOREGROUND_STARTED',
   now() - interval '10 minutes', now() - interval '10 minutes',
   '{"package":"com.example.chat"}'::jsonb, now() + interval '72 hours');

insert into public.usage_buckets
  (family_id, device_id, local_date, package_name, foreground_seconds)
values
  ('a2000000-0000-0000-0000-000000000001', 'a3000000-0000-0000-0000-000000000001',
   current_date, 'com.example.chat', 600);

insert into public.backups (device_id, sha256, size_bytes) values
  ('a3000000-0000-0000-0000-000000000001', repeat('c', 64), 1024);

insert into public.restore_authorizations
  (family_id, device_id, code_hash, created_by, expires_at)
values
  ('a2000000-0000-0000-0000-000000000001', 'a3000000-0000-0000-0000-000000000001',
   'hash-1', 'a1000000-0000-0000-0000-000000000001', now() + interval '15 minutes');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- The role vocabulary and the two structural rules
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$insert into public.family_memberships (family_id, user_id, role, status)
    values ('a2000000-0000-0000-0000-000000000001',
            'a1000000-0000-0000-0000-000000000002', 'caregiver', 'active')$$,
  '23514', null,
  'the role column has no fourth name: caregiver is not a tier in this product');

select extensions.throws_ok(
  $$update public.family_memberships
       set expires_at = now() + interval '1 day'
     where family_id = 'a2000000-0000-0000-0000-000000000001'
       and user_id = 'a1000000-0000-0000-0000-000000000001'$$,
  '23514', null,
  'an owner cannot be given an expiry, so the last owner cannot lapse by the clock');

select extensions.is(
  (select count(*)::int from pg_constraint
    where conname = 'family_memberships_owner_never_expires'),
  1,
  'the owner-never-expires rule is a table constraint, not a page check');

-- ---------------------------------------------------------------------------
-- A lapsed membership is a stranger everywhere at once
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"a1000000-0000-0000-0000-000000000004","role":"authenticated"}';

select extensions.is(
  public.is_family_member('a2000000-0000-0000-0000-000000000001'),
  false,
  'a lapsed membership is not a membership');

select extensions.is(
  public.has_family_role('a2000000-0000-0000-0000-000000000001', array['owner','parent','viewer']),
  false,
  'a lapsed membership holds no role at all');

select extensions.is(
  public.family_role_of('a2000000-0000-0000-0000-000000000001') is null,
  true,
  'the portal cannot draw a role for a lapsed adult');

select extensions.throws_ok(
  $$select public.require_family_role('a2000000-0000-0000-0000-000000000001', array['viewer'])$$,
  'PT403', 'FORBIDDEN',
  'an expired adult is refused by name rather than told the family does not exist');

-- KB-S0-1A3 removed the table grant, so a lapsed viewer reads no diary row for a stronger
-- reason than the policy: there is no table read for the policy to filter.
select extensions.throws_ok(
  $$ select count(*) from public.device_events
      where device_id = 'a3000000-0000-0000-0000-000000000001' $$,
  '42501', null,
  'a lapsed viewer reads no diary row, because no API role reads the table at all');
reset role;

-- ---------------------------------------------------------------------------
-- Class D is not a viewer's to read
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"a1000000-0000-0000-0000-000000000003","role":"authenticated"}';

-- KB-S0-1A3 removed the grant, so the table refuses a viewer outright. That is what "the
-- table refuses her, not only the RPC" means now: there is no row-level decision left to
-- make, which is the stronger statement.
select extensions.throws_ok(
  $$ select count(*) from public.device_events
      where device_id = 'a3000000-0000-0000-0000-000000000001' $$,
  '42501', null,
  'a viewer reads no diary row: the table refuses her, not only the RPC');

select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'a2000000-0000-0000-0000-000000000001'),
  0,
  'a viewer reads no audit row');

select extensions.is(
  (select count(*)::int from public.restore_authorizations
    where device_id = 'a3000000-0000-0000-0000-000000000001'),
  0,
  'a viewer reads no restore authorization');

select extensions.is(
  (select count(*)::int from public.backups
    where device_id = 'a3000000-0000-0000-0000-000000000001'),
  0,
  'a viewer reads no backup registry row');

select extensions.is(
  (select count(*)::int from public.usage_buckets
    where device_id = 'a3000000-0000-0000-0000-000000000001'),
  1,
  'a viewer does read the usage figure: that is the one thing her tier is for');

select extensions.is(
  public.family_role_of('a2000000-0000-0000-0000-000000000001'),
  'viewer',
  'the portal is told which tier the caller holds');

select extensions.is(
  (public.rpc_list_members_v1('a2000000-0000-0000-0000-000000000001') -> 'members') #>> '{0,role}',
  'owner',
  'the member list is readable by every tier and ordered owner first');

select extensions.throws_ok(
  $$select public.rpc_set_member_role_v1('a2000000-0000-0000-0000-000000000001',
                                         'a1000000-0000-0000-0000-000000000002',
                                         'viewer')$$,
  'PT403', 'FORBIDDEN',
  'a viewer cannot manage roles');

-- A viewer may end her own access, and only her own. Removing somebody else is asked
-- first: once she has left she is not a member, and the refusal would say NOT_FOUND
-- rather than FORBIDDEN — a different fact, tested as the same one.
select extensions.throws_ok(
  $$select public.rpc_remove_member_v1('a2000000-0000-0000-0000-000000000001',
                                       'a1000000-0000-0000-0000-000000000002')$$,
  'PT403', 'FORBIDDEN',
  'a viewer cannot remove somebody else');

select extensions.is(
  (public.rpc_remove_member_v1('a2000000-0000-0000-0000-000000000001',
                               'a1000000-0000-0000-0000-000000000003') ->> 'removed')::boolean,
  true,
  'a viewer may leave a household she was invited into');
reset role;

select extensions.is(
  (select status from public.family_memberships
    where family_id = 'a2000000-0000-0000-0000-000000000001'
      and user_id = 'a1000000-0000-0000-0000-000000000003'),
  'removed',
  'leaving closes the membership instead of deleting who could read the diary');

select extensions.ok(
  exists (select 1 from public.audit_log
           where family_id = 'a2000000-0000-0000-0000-000000000001'
             and action = 'MEMBER_LEFT'),
  'leaving is written into the family audit chain');

-- ---------------------------------------------------------------------------
-- A parent reads the diary; the phone reads its own
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"a1000000-0000-0000-0000-000000000002","role":"authenticated"}';

-- KB-S0-1A3: the parent's diary read is the audited reader now, not a table SELECT. The
-- count stays one event; what changed is that the read is recorded.
select extensions.is(
  jsonb_array_length(public.rpc_read_export_v1('a3000000-0000-0000-0000-000000000001')),
  1,
  'a parent reads the diary her household records');

select extensions.ok(
  (select count(*)::int from public.audit_log
    where family_id = 'a2000000-0000-0000-0000-000000000001') > 0,
  'a parent reads the audit chain');

select extensions.is(
  (select count(*)::int from public.backups
    where device_id = 'a3000000-0000-0000-0000-000000000001'),
  1,
  'a parent reads the backup registry');

select extensions.throws_ok(
  $$select public.rpc_remove_member_v1('a2000000-0000-0000-0000-000000000001',
                                       'a1000000-0000-0000-0000-000000000001')$$,
  'PT403', 'FORBIDDEN',
  'a parent cannot remove the owner: removal is the owner tier');
reset role;

set local role authenticated;
set local request.jwt.claims = '{"sub":"a1000000-0000-0000-0000-000000000006","role":"authenticated"}';

-- KB-S0-1A3: the device's own copy comes from the device-side export RPC, which is the
-- device path this sentence meant; the table itself is closed to every API role now.
select extensions.is(
  (public.rpc_export_device_events_v1(
     now() - interval '30 days', now() + interval '1 minute', 1000) ->> 'count')::int,
  1,
  'a phone that is not an adult here still reads its own diary, by the device path');
reset role;

-- ---------------------------------------------------------------------------
-- The last owner
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"a1000000-0000-0000-0000-000000000005","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_set_member_role_v1('a2000000-0000-0000-0000-000000000002',
                                         'a1000000-0000-0000-0000-000000000005',
                                         'parent')$$,
  'PT409', 'LAST_OWNER',
  'the only owner cannot demote herself out of the household');

select extensions.throws_ok(
  $$select public.rpc_remove_member_v1('a2000000-0000-0000-0000-000000000002',
                                       'a1000000-0000-0000-0000-000000000005')$$,
  'PT409', 'LAST_OWNER',
  'the only owner cannot remove herself either');
reset role;

select extensions.throws_ok(
  $$update public.family_memberships
       set status = 'removed'
     where family_id = 'a2000000-0000-0000-0000-000000000002'
       and user_id = 'a1000000-0000-0000-0000-000000000005'$$,
  'PT409', 'LAST_OWNER',
  'the guard is on the table, so a path nobody wrote yet is guarded too');

-- ---------------------------------------------------------------------------
-- An owner may hand out ownership, and the guard then allows the old owner to step down
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"a1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  (public.rpc_set_member_role_v1('a2000000-0000-0000-0000-000000000001',
                                 'a1000000-0000-0000-0000-000000000002',
                                 'owner') ->> 'changed')::boolean,
  true,
  'an owner can promote a co-parent');

select extensions.is(
  public.family_role_of('a2000000-0000-0000-0000-000000000001'),
  'owner',
  'the promoting owner keeps her own role');
reset role;

select extensions.is(
  (select role from public.family_memberships
    where family_id = 'a2000000-0000-0000-0000-000000000001'
      and user_id = 'a1000000-0000-0000-0000-000000000002'),
  'owner',
  'the promotion is stored');

select extensions.ok(
  exists (select 1 from public.audit_log
           where family_id = 'a2000000-0000-0000-0000-000000000001'
             and action = 'MEMBER_ROLE_CHANGED'
             and detail ->> 'to' = 'owner'),
  'a role change names who and what in the audit chain');

-- With two owners, one may step down.
set local role authenticated;
set local request.jwt.claims = '{"sub":"a1000000-0000-0000-0000-000000000001","role":"authenticated"}';
select extensions.is(
  (public.rpc_set_member_role_v1('a2000000-0000-0000-0000-000000000001',
                                 'a1000000-0000-0000-0000-000000000001',
                                 'parent') ->> 'role'),
  'parent',
  'an owner may step down once another owner exists');
reset role;

select extensions.throws_ok(
  $$select public.rpc_set_member_role_v1('a2000000-0000-0000-0000-000000000001',
                                         'a1000000-0000-0000-0000-000000000001',
                                         'caregiver')$$,
  'PT403', 'FORBIDDEN',
  'the owner who stepped down can no longer manage roles at all');

-- ---------------------------------------------------------------------------
-- The owner who remains can put an expiry on a co-parent, and the RPC refuses a past one
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"a1000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_set_member_role_v1('a2000000-0000-0000-0000-000000000001',
                                         'a1000000-0000-0000-0000-000000000001',
                                         'caregiver')$$,
  'PT400', 'VALIDATION_FAILED',
  'an unknown tier is refused by the owner, with the three names in the detail');
select extensions.throws_ok(
  $$select public.rpc_set_member_role_v1('a2000000-0000-0000-0000-000000000001',
                                         'a1000000-0000-0000-0000-000000000001',
                                         'viewer', now() - interval '1 minute')$$,
  'PT400', 'VALIDATION_FAILED',
  'an expiry in the past is refused instead of creating access that never worked');

select extensions.is(
  (public.rpc_set_member_role_v1('a2000000-0000-0000-0000-000000000001',
                                 'a1000000-0000-0000-0000-000000000001',
                                 'viewer', now() + interval '2 hours') ->> 'role'),
  'viewer',
  'an owner can lend a viewer seat for a bounded time');
reset role;

select extensions.ok(
  (select expires_at is not null from public.family_memberships
    where family_id = 'a2000000-0000-0000-0000-000000000001'
      and user_id = 'a1000000-0000-0000-0000-000000000001'),
  'the borrowed seat carries its end date');

select * from extensions.finish();
rollback;
