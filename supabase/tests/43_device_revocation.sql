-- 43 — removing a phone from a family
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(12);

-- ---------------------------------------------------------------------------
-- fixtures
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('66666666-6666-6666-6666-666666666666'),
  ('77777777-7777-7777-7777-777777777777'),
  ('88888888-8888-8888-8888-888888888888');

insert into public.users (id, display_name) values
  ('66666666-6666-6666-6666-666666666666', 'Parent'),
  ('77777777-7777-7777-7777-777777777777', 'Stranger'),
  ('88888888-8888-8888-8888-888888888888', 'Old handset user');

insert into public.families (id, name, created_by, timezone) values
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', 'Revoke Family',
   '66666666-6666-6666-6666-666666666666', 'America/Los_Angeles');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', '66666666-6666-6666-6666-666666666666', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint,
                            enrollment_state, platform, os_version)
values
  ('dddddddd-0000-0000-0000-0000000000a1', 'cccccccc-cccc-cccc-cccc-cccccccccccc',
   '88888888-8888-8888-8888-888888888888', 'Old handset', 'k', 'fp-old', 'active', 'android', '13'),
  ('dddddddd-0000-0000-0000-0000000000a2', 'cccccccc-cccc-cccc-cccc-cccccccccccc',
   '66666666-6666-6666-6666-666666666666', 'Stays', 'k', 'fp-stays', 'active', 'android', '13');

-- A queued command for the phone that is about to go away, and one for the phone that
-- stays. Removing the first must strand nothing for it to pick up later.
insert into public.commands (family_id, device_id, kind, payload, issued_by, expires_at, state)
values
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', 'dddddddd-0000-0000-0000-0000000000a1',
   'pause', '{}'::jsonb, '66666666-6666-6666-6666-666666666666', now() + interval '1 hour', 'queued'),
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', 'dddddddd-0000-0000-0000-0000000000a2',
   'pause', '{}'::jsonb, '66666666-6666-6666-6666-666666666666', now() + interval '1 hour', 'queued');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- a stranger cannot remove someone else's phone
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"77777777-7777-7777-7777-777777777777","role":"authenticated"}';

-- Not FORBIDDEN: the row is invisible to a non-member, so the honest answer is that it
-- was not found. That also declines to confirm a device id belongs to another family.
select extensions.throws_ok(
  $$select public.rpc_revoke_device_v1('dddddddd-0000-0000-0000-0000000000a1')$$,
  'PT404', 'NOT_FOUND',
  'a non-member cannot remove a device, and is not told it exists');

-- A viewer sees the diary but must not change the household; this is the branch the
-- role check actually guards.
-- Clients have no INSERT grant on family_memberships; the fixture has to be seeded by
-- the owner, then the role and claims restored for the assertion.
reset role;
insert into public.family_memberships (family_id, user_id, role, status) values
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', '77777777-7777-7777-7777-777777777777', 'viewer', 'active');

set local role authenticated;
set local request.jwt.claims = '{"sub":"77777777-7777-7777-7777-777777777777","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_revoke_device_v1('dddddddd-0000-0000-0000-0000000000a1')$$,
  'PT403', 'FORBIDDEN',
  'a viewer cannot remove a phone');

-- ---------------------------------------------------------------------------
-- the parent can
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"66666666-6666-6666-6666-666666666666","role":"authenticated"}';

select extensions.is(
  (public.rpc_revoke_device_v1('dddddddd-0000-0000-0000-0000000000a1')) ->> 'cancelled_commands',
  '1',
  'the queued pause for the removed phone is cancelled with it');

reset role;
select extensions.is(
  (select enrollment_state from public.devices where id = 'dddddddd-0000-0000-0000-0000000000a1'),
  'revoked',
  'the device is marked revoked, not deleted');

select extensions.ok(
  (select revoked_at is not null and revoked_by = '66666666-6666-6666-6666-666666666666'
     from public.devices where id = 'dddddddd-0000-0000-0000-0000000000a1'),
  'the removal records who did it and when');

select extensions.is(
  (select state from public.commands
    where device_id = 'dddddddd-0000-0000-0000-0000000000a2'),
  'queued',
  'the other phone keeps its queued command');

select extensions.is(
  (select count(*)::int from public.audit_log
    where action = 'REVOKE_DEVICE' and target_id = 'dddddddd-0000-0000-0000-0000000000a1'),
  1,
  'the removal is in the audit log');

select extensions.is(
  (select count(*)::int from public.devices where family_id = 'cccccccc-cccc-cccc-cccc-cccccccccccc'),
  2,
  'the row stays, so its history still resolves');

-- ---------------------------------------------------------------------------
-- a revoked phone is not a live phone
-- ---------------------------------------------------------------------------
select extensions.is(
  (select count(*)::int from public.devices
    where family_id = 'cccccccc-cccc-cccc-cccc-cccccccccccc'
      and enrollment_state <> 'revoked'),
  1,
  'only one device is left in the list');

set local role authenticated;
set local request.jwt.claims = '{"sub":"66666666-6666-6666-6666-666666666666","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_revoke_device_v1('dddddddd-0000-0000-0000-0000000000a1')$$,
  'PT409', 'CONFLICT_STATE',
  'removing it twice is a conflict, not a second removal');

select extensions.throws_ok(
  $$select public.rpc_revoke_device_v1('dddddddd-0000-0000-0000-0000000000ff')$$,
  'PT404', 'NOT_FOUND',
  'an unknown device is not found');

-- ---------------------------------------------------------------------------
-- and the phone cannot keep reporting
-- ---------------------------------------------------------------------------
-- Every device RPC resolves its caller through current_device_id(), which only matches
-- a device whose enrollment_state is 'active'. That is what makes revocation real rather
-- than cosmetic: the removed handset has no endpoint left to post to.
set local request.jwt.claims = '{"sub":"88888888-8888-8888-8888-888888888888","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_ingest_events_v1('[]'::jsonb)$$,
  'PT403', 'FORBIDDEN',
  'the removed phone can no longer ingest events');

select * from extensions.finish();
rollback;
