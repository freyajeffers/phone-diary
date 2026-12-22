-- 63b — Wave S0-1 A2: enrolment, invite, custody, usage and inventory state machines
--
-- The six things this suite holds, in the order the migration introduces them:
--
--   §1  R8-03  a phone that is not active — revoked, or in a household being deleted — cannot
--              ingest, and the check happens under a row lock rather than from a read.
--   §2  R8-02  a same-email claim cannot be made by an anonymous session, is always audited,
--              and under split custody needs the second parent's key.
--   §3  R9-SM-02  invites are addressed; anonymous sessions cannot accept them; adding,
--              promoting, demoting or removing a parent needs both keys when latched.
--   §4  R9-SM-03  an install_id cannot move another household's live row, and a K_device
--              swap under split custody needs attested re-enrolment or both parents.
--   §5  R7-01  usage buckets name their device batch, the day has a recomputable Merkle
--              root, and the witness checkpoint carries it.
--   §6  R7-02  capture blocks belong to the signed policy, and an app label only changes
--              with a new device batch.
--
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;

-- ---------------------------------------------------------------------------
-- fixtures
-- ---------------------------------------------------------------------------
insert into auth.users (id, email, email_confirmed_at) values
  ('a0000000-0000-0000-0000-000000000001', 'owner@example.test', now()),
  ('a0000000-0000-0000-0000-000000000002', 'coparent@example.test', now()),
  ('a0000000-0000-0000-0000-000000000003', 'device-one@device.test', null),
  ('a0000000-0000-0000-0000-000000000005', 'device-three@device.test', null),
  ('a0000000-0000-0000-0000-000000000006', 'stranger@example.test', null),
  ('a0000000-0000-0000-0000-000000000007', 'dup@example.test', now()),
  ('a0000000-0000-0000-0000-000000000008', 'Dup@Example.test', now()),
  ('a0000000-0000-0000-0000-000000000009', 'unconfirmed-invitee@example.test', null),
  ('a0000000-0000-0000-0000-00000000000a', 'invitee@example.test', now()),
  ('a0000000-0000-0000-0000-00000000000b', 'device-four@device.test', null),
  ('a0000000-0000-0000-0000-00000000000c', 'device-five@device.test', null),
  ('a0000000-0000-0000-0000-00000000000d', 'dup2@example.test', now()),
  ('a0000000-0000-0000-0000-00000000000e', 'DUP2@example.test', now()),
  ('a0000000-0000-0000-0000-00000000000f', 'device-six@device.test', null);

insert into public.users (id, display_name)
select id, 'fixture' from auth.users
where id::text like 'a0000000-0000-0000-0000-0000000000%';

insert into public.families (id, name, created_by) values
  ('f1000000-0000-0000-0000-000000000001', 'Latched Household',
   'a0000000-0000-0000-0000-000000000001'),
  ('f2000000-0000-0000-0000-000000000002', 'Other Household',
   'a0000000-0000-0000-0000-000000000006'),
  ('f3000000-0000-0000-0000-000000000003', 'Single Parent Household',
   'a0000000-0000-0000-0000-000000000001'),
  ('f4000000-0000-0000-0000-000000000004', 'Deleting Household',
   'a0000000-0000-0000-0000-000000000001'),
  ('f5000000-0000-0000-0000-000000000005', 'Split Custody Claim',
   'a0000000-0000-0000-0000-000000000007'),
  ('f6000000-0000-0000-0000-000000000006', 'Plain Claim',
   'a0000000-0000-0000-0000-00000000000d');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('f1000000-0000-0000-0000-000000000001', 'a0000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('f1000000-0000-0000-0000-000000000001', 'a0000000-0000-0000-0000-000000000002', 'parent', 'active'),
  ('f2000000-0000-0000-0000-000000000002', 'a0000000-0000-0000-0000-000000000006', 'owner', 'active'),
  ('f3000000-0000-0000-0000-000000000003', 'a0000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('f4000000-0000-0000-0000-000000000004', 'a0000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('f5000000-0000-0000-0000-000000000005', 'a0000000-0000-0000-0000-000000000007', 'owner', 'active'),
  ('f5000000-0000-0000-0000-000000000005', 'a0000000-0000-0000-0000-000000000002', 'parent', 'active'),
  ('f6000000-0000-0000-0000-000000000006', 'a0000000-0000-0000-0000-00000000000d', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint,
                            enrollment_state, install_id) values
  ('d1000000-0000-0000-0000-000000000001', 'f1000000-0000-0000-0000-000000000001',
   'a0000000-0000-0000-0000-000000000003', 'Device One', 'key-d1', 'fp-d1-0000000001', 'active', 'install-d1'),
  ('d1000000-0000-0000-0000-000000000003', 'f1000000-0000-0000-0000-000000000001',
   null, 'Device Three', 'key-d3', 'fp-d3-0000000003', 'revoked', 'install-d3'),
  ('d2000000-0000-0000-0000-000000000002', 'f2000000-0000-0000-0000-000000000002',
   'a0000000-0000-0000-0000-000000000006', 'Other Device', 'key-d2', 'fp-d2-0000000002', 'active', 'install-shared'),
  ('d4000000-0000-0000-0000-000000000004', 'f4000000-0000-0000-0000-000000000004',
   'a0000000-0000-0000-0000-00000000000f', 'Doomed Device', 'key-d4', 'fp-d4-0000000004', 'active', 'install-d4'),
  ('d3000000-0000-0000-0000-000000000003', 'f3000000-0000-0000-0000-000000000003',
   'a0000000-0000-0000-0000-00000000000b', 'Single Parent Device', 'key-d5', 'fp-d5-0000000005', 'active', 'install-f3'),
  ('d6000000-0000-0000-0000-000000000006', 'f1000000-0000-0000-0000-000000000001',
   'a0000000-0000-0000-0000-00000000000c', 'Same Household Device', 'key-d6', 'fp-d6-0000000006', 'active', 'install-swap');

-- Two custody keys in the first household, one in the fifth, none anywhere else: that is
-- what "latched" means, and it is derived from the keys rather than flagged.
insert into public.family_parent_keys (family_id, user_id, key_fingerprint, public_key_pem) values
  ('f1000000-0000-0000-0000-000000000001', 'a0000000-0000-0000-0000-000000000001', 'kp-owner-a', 'pem-a'),
  ('f1000000-0000-0000-0000-000000000001', 'a0000000-0000-0000-0000-000000000002', 'kp-parent-b', 'pem-b'),
  ('f5000000-0000-0000-0000-000000000005', 'a0000000-0000-0000-0000-000000000007', 'kp-claim-a', 'pem-c'),
  ('f5000000-0000-0000-0000-000000000005', 'a0000000-0000-0000-0000-000000000002', 'kp-claim-b', 'pem-d');

-- The household whose deletion is pending, so ingest must refuse it.
update public.families set deletion_state = 'pending_deletion'
 where id = 'f4000000-0000-0000-0000-000000000004';

-- Pairing codes the enrolment tests spend.
insert into public.enrollment_sessions (family_id, code_hash, created_by, expires_at) values
  ('f1000000-0000-0000-0000-000000000001', extensions.digest('CODECROSS', 'sha256'),
   'a0000000-0000-0000-0000-000000000001', now() + interval '15 minutes'),
  ('f1000000-0000-0000-0000-000000000001', extensions.digest('CODESAMEFAMILY', 'sha256'),
   'a0000000-0000-0000-0000-000000000001', now() + interval '15 minutes'),
  ('f1000000-0000-0000-0000-000000000001', extensions.digest('CODESWAPSPLIT', 'sha256'),
   'a0000000-0000-0000-0000-000000000001', now() + interval '15 minutes'),
  ('f1000000-0000-0000-0000-000000000001', extensions.digest('CODESWAPALLOWED', 'sha256'),
   'a0000000-0000-0000-0000-000000000001', now() + interval '15 minutes'),
  ('f3000000-0000-0000-0000-000000000003', extensions.digest('CODESINGLEPARENT', 'sha256'),
   'a0000000-0000-0000-0000-000000000001', now() + interval '15 minutes'),
  ('f1000000-0000-0000-0000-000000000001', extensions.digest('CODEREVOKEDROW', 'sha256'),
   'a0000000-0000-0000-0000-000000000001', now() + interval '15 minutes');

create temporary table pem as select
  E'-----BEGIN PUBLIC KEY-----\nMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAtest\n-----END PUBLIC KEY-----'::text as body;

-- Signed inventory and capture-block fixtures (R7-02). See the file's header:
-- the database checks shape, key binding and payload coverage; the device
-- checks the signature itself.
\i lib/signed_inventory_fixtures.psql

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).
grant select on pem to authenticated;

select extensions.plan(57);

-- ===========================================================================
-- §1  R8-03: the device row is locked, and an inactive phone is refused
-- ===========================================================================

-- The lock itself is unprovable from one session (it is released at commit), so it is
-- pinned where it lives: in the bodies that must take it before deciding anything.
select extensions.ok(
  strpos(pg_get_functiondef('public.ingest_events_for_device(uuid,jsonb)'::regprocedure),
         'pd_require_active_device') > 0,
  'the ingest core takes the device row before it reads anything else');

select extensions.ok(
  strpos(pg_get_functiondef('public.rpc_sync_v1(jsonb)'::regprocedure),
         'pd_require_active_device') > 0,
  'the sync envelope takes the same lock first');

select extensions.ok(
  strpos(pg_get_functiondef('public.pd_require_active_device(uuid,boolean)'::regprocedure),
         'for share') > 0
  and strpos(pg_get_functiondef('public.pd_require_active_device(uuid,boolean)'::regprocedure),
             'for no key update') > 0,
  'the helper offers FOR SHARE and a no-deadlock exclusive mode for last_seen_at writers');

select extensions.throws_ok(
  $$select public.ingest_events_for_device('d1000000-0000-0000-0000-000000000003', '[]'::jsonb)$$,
  'PT403', 'FORBIDDEN',
  'a revoked phone cannot ingest, even through the core every path shares');

select extensions.throws_ok(
  $$select public.ingest_events_for_device('d4000000-0000-0000-0000-000000000004', '[]'::jsonb)$$,
  'PT403', 'FORBIDDEN',
  'a phone in a household pending deletion cannot ingest');

select extensions.throws_ok(
  $$select public.ingest_events_for_device('dfffffff-0000-0000-0000-0000000000ff', '[]'::jsonb)$$,
  'PT404', 'NOT_FOUND',
  'an unknown device is not found rather than forbidden');

-- ===========================================================================
-- §2  R8-02: a same-email claim is audited, gated and never anonymous
-- ===========================================================================

set local role authenticated;
set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-000000000008","role":"authenticated","is_anonymous":true}';

select extensions.throws_ok(
  $$select public.rpc_claim_same_email_v1()$$,
  'PT401', 'UNAUTHENTICATED',
  'an anonymous session cannot claim another account');

-- The latched household: the old account owns it, and two custody keys exist.
set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-000000000008","role":"authenticated"}';

select extensions.is(
  (public.rpc_claim_same_email_v1()) ->> 'reason',
  'second-parent-required',
  'under split custody a claim waits for the second parent');

reset role;
select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'f5000000-0000-0000-0000-000000000005'
      and action = 'CLAIM_SAME_EMAIL'
      and detail ->> 'outcome' = 'refused'),
  1,
  'and the refusal is in the household chain, not silent');

-- Both keys approve the claim for the in-flight caller. The authorization is only a
-- claim of approval: pd_take_two_of_two counts the approvals it rests on, so the two
-- custody keys must actually be recorded, not just the state column set.
insert into public.family_authorizations (
  family_id, action, target_user, state, approved_at, created_by)
values ('f5000000-0000-0000-0000-000000000005', 'claim_same_email',
        'a0000000-0000-0000-0000-000000000008', 'approved', now(),
        'a0000000-0000-0000-0000-000000000007');

insert into public.family_authorization_approvals
  (authorization_id, family_id, user_id, key_fingerprint, signature)
select a.id, 'f5000000-0000-0000-0000-000000000005',
       'a0000000-0000-0000-0000-000000000007', 'kp-claim-a', repeat('a', 64)
  from public.family_authorizations a
 where a.family_id = 'f5000000-0000-0000-0000-000000000005'
   and a.action = 'claim_same_email' and a.state = 'approved';

insert into public.family_authorization_approvals
  (authorization_id, family_id, user_id, key_fingerprint, signature)
select a.id, 'f5000000-0000-0000-0000-000000000005',
       'a0000000-0000-0000-0000-000000000002', 'kp-claim-b', repeat('b', 64)
  from public.family_authorizations a
 where a.family_id = 'f5000000-0000-0000-0000-000000000005'
   and a.action = 'claim_same_email' and a.state = 'approved';

set local role authenticated;
set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-000000000008","role":"authenticated"}';

select extensions.is(
  (public.rpc_claim_same_email_v1()) ->> 'linked',
  'true',
  'with both keys the claim goes through');

reset role;
select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'f5000000-0000-0000-0000-000000000005'
      and action = 'CLAIM_SAME_EMAIL'
      and detail ->> 'outcome' = 'linked'),
  1,
  'and the transfer is audited in the family it moved');

-- A household without custody keys claims on the address alone, and is still audited.
set local role authenticated;
set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-00000000000e","role":"authenticated"}';

select extensions.is(
  (public.rpc_claim_same_email_v1()) ->> 'linked',
  'true',
  'a household without custody keys claims on the address alone');

reset role;
select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'f6000000-0000-0000-0000-000000000006'
      and action = 'CLAIM_SAME_EMAIL'),
  1,
  'and that claim is audited too');

-- ===========================================================================
-- §3  R9-SM-02: addresses, anonymity and two keys on the membership
-- ===========================================================================

insert into public.family_invites (family_id, email, role, token_hash, expires_at, created_by)
values
  ('f1000000-0000-0000-0000-000000000001', 'invitee@example.test', 'parent',
   extensions.digest('INVITE-ADDRESSED-TOKEN', 'sha256'), now() + interval '1 hour',
   'a0000000-0000-0000-0000-000000000001'),
  ('f1000000-0000-0000-0000-000000000001', 'invitee@example.test', 'parent',
   extensions.digest('INVITE-SOMEONE-ELSE-TOKEN', 'sha256'), now() + interval '1 hour',
   'a0000000-0000-0000-0000-000000000001'),
  ('f1000000-0000-0000-0000-000000000001', 'unconfirmed-invitee@example.test', 'parent',
   extensions.digest('INVITE-UNCONFIRMED-TOKEN', 'sha256'), now() + interval '1 hour',
   'a0000000-0000-0000-0000-000000000001'),
  ('f1000000-0000-0000-0000-000000000001', null, 'parent',
   extensions.digest('INVITE-ANONYMOUS-TOKEN', 'sha256'), now() + interval '1 hour',
   'a0000000-0000-0000-0000-000000000001');

set local role authenticated;
set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-000000000006","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_accept_invite_v1('INVITE-SOMEONE-ELSE-TOKEN')$$,
  'PT403', 'FORBIDDEN',
  'an invite addressed to one address cannot be accepted by another person');

set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-000000000009","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_accept_invite_v1('INVITE-UNCONFIRMED-TOKEN')$$,
  'PT403', 'FORBIDDEN',
  'an unconfirmed address matches nothing');

set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-00000000000a","role":"authenticated"}';

select extensions.is(
  (public.rpc_accept_invite_v1('INVITE-ADDRESSED-TOKEN')) ->> 'role',
  'parent',
  'the address the invite names can accept it');

set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-000000000008","role":"authenticated","is_anonymous":true}';

select extensions.throws_ok(
  $$select public.rpc_accept_invite_v1('INVITE-ANONYMOUS-TOKEN')$$,
  'PT401', 'UNAUTHENTICATED',
  'an anonymous session cannot accept an invite at all');

-- Adding a parent to a latched household needs both keys.
set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_create_invite_v1('f1000000-0000-0000-0000-000000000001', 'parent')$$,
  'PT403', 'SECOND_PARENT_REQUIRED',
  'inviting another parent needs the second key');

reset role;
insert into public.family_authorizations (
  family_id, action, state, approved_at, created_by)
values ('f1000000-0000-0000-0000-000000000001', 'add_parent', 'approved', now(),
        'a0000000-0000-0000-0000-000000000001');

-- An authorization is only approved if two distinct custody keys approved it; the
-- state column alone is a claim. Record both of this household's keys.
insert into public.family_authorization_approvals
  (authorization_id, family_id, user_id, key_fingerprint, signature)
select a.id, 'f1000000-0000-0000-0000-000000000001',
       'a0000000-0000-0000-0000-000000000001', 'kp-owner-a', repeat('a', 64)
  from public.family_authorizations a
 where a.family_id = 'f1000000-0000-0000-0000-000000000001'
   and a.action = 'add_parent' and a.state = 'approved';

insert into public.family_authorization_approvals
  (authorization_id, family_id, user_id, key_fingerprint, signature)
select a.id, 'f1000000-0000-0000-0000-000000000001',
       'a0000000-0000-0000-0000-000000000002', 'kp-parent-b', repeat('b', 64)
  from public.family_authorizations a
 where a.family_id = 'f1000000-0000-0000-0000-000000000001'
   and a.action = 'add_parent' and a.state = 'approved';

set local role authenticated;
set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.ok(
  (public.rpc_create_invite_v1('f1000000-0000-0000-0000-000000000001', 'parent')) ? 'token',
  'with both keys the invite is issued');

-- Demoting a parent is a custody change; so is removing one.
select extensions.throws_ok(
  $$select public.rpc_set_member_role_v1(
      'f1000000-0000-0000-0000-000000000001',
      'a0000000-0000-0000-0000-000000000002', 'viewer')$$,
  'PT403', 'SECOND_PARENT_REQUIRED',
  'demoting a parent needs both keys');

select extensions.throws_ok(
  $$select public.rpc_remove_member_v1(
      'f1000000-0000-0000-0000-000000000001',
      'a0000000-0000-0000-0000-000000000002')$$,
  'PT403', 'SECOND_PARENT_REQUIRED',
  'removing another parent needs both keys');

reset role;
insert into public.family_authorizations (
  family_id, action, target_user, state, approved_at, created_by)
values ('f1000000-0000-0000-0000-000000000001', 'demote_parent',
        'a0000000-0000-0000-0000-000000000002', 'approved', now(),
        'a0000000-0000-0000-0000-000000000002');

insert into public.family_authorization_approvals
  (authorization_id, family_id, user_id, key_fingerprint, signature)
select a.id, 'f1000000-0000-0000-0000-000000000001',
       'a0000000-0000-0000-0000-000000000001', 'kp-owner-a', repeat('a', 64)
  from public.family_authorizations a
 where a.family_id = 'f1000000-0000-0000-0000-000000000001'
   and a.action = 'demote_parent' and a.state = 'approved';

insert into public.family_authorization_approvals
  (authorization_id, family_id, user_id, key_fingerprint, signature)
select a.id, 'f1000000-0000-0000-0000-000000000001',
       'a0000000-0000-0000-0000-000000000002', 'kp-parent-b', repeat('b', 64)
  from public.family_authorizations a
 where a.family_id = 'f1000000-0000-0000-0000-000000000001'
   and a.action = 'demote_parent' and a.state = 'approved';

set local role authenticated;
set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  (public.rpc_set_member_role_v1('f1000000-0000-0000-0000-000000000001',
                                 'a0000000-0000-0000-0000-000000000002', 'viewer')) ->> 'role',
  'viewer',
  'with both keys the demotion lands');

-- One key holder may leave on their own: a person may always end their own access.
set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.is(
  (public.rpc_remove_member_v1('f1000000-0000-0000-0000-000000000001',
                                'a0000000-0000-0000-0000-000000000002')) ->> 'removed',
  'true',
  'a parent may leave without the other key');

-- An approval must come from a registered custody key, not merely from a member. 000a
-- accepted an invite a moment ago and is a parent here, holding no custody key.
set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-00000000000a","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_authorize_family_action_v1(
      'f1000000-0000-0000-0000-000000000001', 'add_parent', 'not-a-key',
      repeat('s', 40))$$,
  'PT403', 'FORBIDDEN',
  'an approval needs an active custody key of the household');

-- And two signatures from one person are one signature.
set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  (public.rpc_authorize_family_action_v1(
     'f1000000-0000-0000-0000-000000000001', 'device_transfer', 'kp-owner-a',
     repeat('s', 40), null, 'd6000000-0000-0000-0000-000000000006')) ->> 'state',
  'pending',
  'one parent''s signature is not an authorization');

select extensions.throws_ok(
  $$select public.rpc_authorize_family_action_v1(
      'f1000000-0000-0000-0000-000000000001', 'device_transfer', 'kp-owner-a',
      repeat('s', 40), null, 'd6000000-0000-0000-0000-000000000006')$$,
  'PT409', 'CONFLICT_STATE',
  'and the same parent cannot sign twice');

-- ===========================================================================
-- §4  R9-SM-03: install_id adoption and K_device swaps
-- ===========================================================================

-- No session at all: ensure_user refuses before any row is read.
set local request.jwt.claims = '{}';

select extensions.throws_ok(
  $$select public.rpc_enroll_device_v1(
      'CODECROSS', 'Phone', (select body from pem), 'fp-d2-0000000002', 'install-shared')$$,
  'PT401', 'UNAUTHENTICATED',
  'an unauthenticated caller cannot enrol or adopt anything');

-- A live row in another household, belonging to another account.
set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_enroll_device_v1(
      'CODECROSS', 'Phone', (select body from pem), 'fp-d2-0000000002', 'install-shared')$$,
  'PT409', 'CONFLICT_STATE',
  'an install_id cannot move another household''s live device row');

-- The same installation, a new anonymous account, the household that issued the code:
-- that is the duplicate this function exists to prevent, and it stays allowed. The
-- adopting account has no device of its own, because `devices.user_id` is unique.
set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-00000000000a","role":"authenticated"}';

select extensions.is(
  (public.rpc_enroll_device_v1(
     'CODESAMEFAMILY', 'Phone', (select body from pem), 'fp-d6-0000000006', 'install-swap')
  ) ->> 'reused',
  'true',
  'a reinstall into the same household adopts its row');

-- A revoked row has nothing left to take, so it can be adopted from anywhere.
set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-00000000000c","role":"authenticated"}';

select extensions.is(
  (public.rpc_enroll_device_v1(
     'CODEREVOKEDROW', 'Phone', (select body from pem), 'fp-new-revoked-01', 'install-d3')
  ) ->> 'reused',
  'true',
  'a revoked row is adopted rather than duplicated');

-- The latched household refuses a silent key swap on a live row.
set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-000000000005","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_enroll_device_v1(
      'CODESWAPSPLIT', 'Phone', (select body from pem), 'fp-new-unproved-01', 'install-d1')$$,
  'PT409', 'CONFLICT_STATE',
  'under split custody a K_device swap needs proof');

-- Both parents authorise this exact swap; the next call goes through and the audit says so.
reset role;
insert into public.family_authorizations (
  family_id, action, target_device, target_fingerprint, state, approved_at, created_by)
values ('f1000000-0000-0000-0000-000000000001', 'device_key_swap',
        'd1000000-0000-0000-0000-000000000001', 'fp-new-proved-0001', 'approved', now(),
        'a0000000-0000-0000-0000-000000000001');

insert into public.family_authorization_approvals
  (authorization_id, family_id, user_id, key_fingerprint, signature)
select a.id, 'f1000000-0000-0000-0000-000000000001',
       'a0000000-0000-0000-0000-000000000001', 'kp-owner-a', repeat('a', 64)
  from public.family_authorizations a
 where a.family_id = 'f1000000-0000-0000-0000-000000000001'
   and a.action = 'device_key_swap' and a.state = 'approved';

insert into public.family_authorization_approvals
  (authorization_id, family_id, user_id, key_fingerprint, signature)
select a.id, 'f1000000-0000-0000-0000-000000000001',
       'a0000000-0000-0000-0000-000000000002', 'kp-parent-b', repeat('b', 64)
  from public.family_authorizations a
 where a.family_id = 'f1000000-0000-0000-0000-000000000001'
   and a.action = 'device_key_swap' and a.state = 'approved';

set local role authenticated;
set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-000000000005","role":"authenticated"}';

select extensions.is(
  (public.rpc_enroll_device_v1(
     'CODESWAPALLOWED', 'Phone', (select body from pem), 'fp-new-proved-0001', 'install-d1')
  ) ->> 'reused',
  'true',
  'with both keys the swap is allowed');

reset role;
select extensions.is(
  (select detail ->> 'key_swapped' from public.audit_log
    where family_id = 'f1000000-0000-0000-0000-000000000001'
      and action = 'REENROLL_DEVICE'
      and target_id = 'd1000000-0000-0000-0000-000000000001'
    order by created_at desc limit 1),
  'true',
  'and the audit record says a key was replaced');

-- A household with one parent cannot produce two signatures, so a repair there is allowed
-- and audited. This is the repair path, not a hole in the latched one.
set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-00000000000b","role":"authenticated"}';

select extensions.is(
  (public.rpc_enroll_device_v1(
     'CODESINGLEPARENT', 'Phone', (select body from pem), 'fp-d5-repaired-01', 'install-f3')
  ) ->> 'reused',
  'true',
  'an unlatched household can repair its own phone');

-- ===========================================================================
-- §5  R7-01: usage evidence and the daily Merkle root
-- ===========================================================================

-- The device row named `install-d1` now belongs to the session below (it was adopted).
set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-000000000005","role":"authenticated"}';

select extensions.ok(
  (public.rpc_ingest_usage_v1(
     '[{"local_date":"2026-12-09","package_name":"com.example.one","foreground_seconds":600}]'::jsonb)
  ) ->> 'sync_proof_id' is not null,
  'a usage batch is recorded as a device proof');

reset role;
select extensions.is(
  (select p.batch_sha256
     from public.usage_buckets u
     join public.device_sync_proofs p on p.id = u.sync_proof_id
    where u.device_id = 'd1000000-0000-0000-0000-000000000001'
      and u.package_name = 'com.example.one'),
  encode(extensions.digest(
    '[{"local_date":"2026-12-09","package_name":"com.example.one","foreground_seconds":600}]'::jsonb::text,
    'sha256'), 'hex'),
  'and the proof is the digest of exactly what was sent');

select extensions.is(
  public.pd_usage_daily_merkle('2026-12-09'),
  public.pd_usage_daily_merkle('2026-12-09'),
  'the daily root is deterministic');

create temporary table merkle_before on commit drop as
  select public.pd_usage_daily_merkle('2026-12-09') as root;

set local role authenticated;
set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-00000000000a","role":"authenticated"}';

select extensions.ok(
  (public.rpc_ingest_usage_v1(
     '[{"local_date":"2026-12-09","package_name":"com.example.two","foreground_seconds":60}]'::jsonb)
  ) ->> 'accepted' = '1',
  'a second phone adds its own bucket');

reset role;
select extensions.isnt(
  public.pd_usage_daily_merkle('2026-12-09'),
  (select root from merkle_before),
  'and the day''s root changes with it');

select extensions.is(
  public.pd_usage_daily_merkle('2026-12-08'),
  encode(extensions.digest(''::bytea, 'sha256'), 'hex'),
  'an empty day has a defined root rather than a missing one');

create temporary table checkpoint_row on commit drop as
  select public.job_witness_checkpoint_v1() as r;

select extensions.is(
  ((select r ->> 'usage_merkle_root' from checkpoint_row)),
  public.pd_usage_daily_merkle((now() at time zone 'UTC')::date),
  'the witness checkpoint carries the day''s usage root');

select extensions.is(
  (select usage_merkle_date from public.witness_checkpoints
    where seq = ((select (r ->> 'seq')::bigint from checkpoint_row))),
  (now() at time zone 'UTC')::date,
  'and the day it belongs to');

select extensions.throws_ok(
  $$delete from public.usage_buckets$$,
  'PT403', 'APPEND_ONLY',
  'usage evidence cannot be deleted');

-- ===========================================================================
-- §6  R7-02: capture blocks come from the signed policy, labels from the device
-- ===========================================================================

insert into public.policies (id, family_id, device_id, created_by, current_revision, status)
values ('b1000000-0000-0000-0000-000000000001', 'f1000000-0000-0000-0000-000000000001',
        'd1000000-0000-0000-0000-000000000001', 'a0000000-0000-0000-0000-000000000001',
        1, 'published');

insert into public.policy_revisions (
  policy_id, family_id, device_id, revision, body, envelope, body_sha256, signature,
  signing_key_id, published_by)
select 'b1000000-0000-0000-0000-000000000001', 'f1000000-0000-0000-0000-000000000001',
       'd1000000-0000-0000-0000-000000000001', 1, body, '{}'::jsonb,
       encode(extensions.digest(body::text, 'sha256'), 'hex'), repeat('a', 64),
       'fixture-key', 'a0000000-0000-0000-0000-000000000001'
from (values ('{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}],"capture":{"blocked_apps":["com.blocked.one"]}}}'::jsonb))
  as v(body);

select extensions.is(
  public.pd_package_in_signed_policy('d1000000-0000-0000-0000-000000000001', 'com.blocked.one'),
  true,
  'the signed policy is what the server reads the block list from');

select extensions.throws_ok(
  $$insert into public.app_capture_blocks (device_id, package_name)
    values ('d1000000-0000-0000-0000-000000000001', 'com.not.in.policy')$$,
  'PT409', 'POLICY_NOT_SIGNED',
  'a block the signed policy does not list cannot be inserted');

set local role authenticated;
set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_block_app_v1(
      'd1000000-0000-0000-0000-000000000001', 'com.not.in.policy')$$,
  'PT409', 'POLICY_NOT_SIGNED',
  'and the portal''s block action cannot bypass the policy either');

select extensions.is(
  (public.rpc_apply_capture_blocks_v1('d1000000-0000-0000-0000-000000000001')) ->> 'added',
  '1',
  'applying the signed policy materialises its block list');

select extensions.throws_ok(
  $$select public.rpc_unblock_app_v1(
      'd1000000-0000-0000-0000-000000000001', 'com.blocked.one')$$,
  'PT409', 'POLICY_NOT_SIGNED',
  'nor can it unblock what the signed policy still blocks');

reset role;
select extensions.ok(
  (select policy_revision = 1 and policy_sha256 is not null
     from public.app_capture_blocks
    where device_id = 'd1000000-0000-0000-0000-000000000001'
      and package_name = 'com.blocked.one'),
  'and the projected row names the revision and its digest');

select extensions.throws_ok(
  $$delete from public.app_capture_blocks
     where device_id = 'd1000000-0000-0000-0000-000000000001'
       and package_name = 'com.blocked.one'$$,
  'PT403', 'POLICY_OWNS_CAPTURE_BLOCKS',
  'a block the signed policy still carries cannot be deleted');

-- Inventory: no proof, no row; a label change needs a new batch.
select extensions.throws_ok(
  $$insert into public.device_apps (device_id, package_name, label)
    values ('d1000000-0000-0000-0000-000000000001', 'com.example.chat', 'Chat')$$,
  'PT403', 'DEVICE_SIGNED_ONLY',
  'an inventory row without a device batch is refused');

set local role authenticated;
set local request.jwt.claims =
  '{"sub":"a0000000-0000-0000-0000-000000000005","role":"authenticated"}';

select extensions.ok(
  (pg_temp.report_signed(
     '[{"package":"com.example.chat","label":"Chat"}]'::jsonb)) ->> 'sync_proof_id' is not null,
  'a device report is recorded as a batch');

reset role;
select extensions.throws_ok(
  $$update public.device_apps set label = 'Spoofed'
     where device_id = 'd1000000-0000-0000-0000-000000000001'
       and package_name = 'com.example.chat'$$,
  'PT403', 'DEVICE_SIGNED_ONLY',
  'a label cannot change without a new device batch');

select pg_temp.signed_batch(
  'f1000000-0000-0000-0000-000000000001', 'd1000000-0000-0000-0000-000000000001',
  '[{"package":"com.example.chat","label":"Chat (renamed)"}]'::jsonb) as second_batch \gset

select extensions.lives_ok(
  format($$select pg_temp.rename_signed_app(
             'd1000000-0000-0000-0000-000000000001', 'com.example.chat',
             'Chat (renamed)', %L::uuid)$$, :'second_batch'),
  'a label that arrives with a new signed device batch is accepted');

select extensions.throws_ok(
  $$delete from public.device_apps
     where device_id = 'd1000000-0000-0000-0000-000000000001'$$,
  'PT403', 'APPEND_ONLY',
  'inventory rows are retired, never deleted');

-- ===========================================================================
-- §7  R9-SM-03: a verified purge can take an authorisation and its approvals
-- ===========================================================================
-- The approvals guard reads the household from the approval's own row. At the moment a
-- cascade removes them, the authorisation they name is already gone, so a lookup through
-- it would find nothing and refuse the purge — which would make any household that ever
-- ran a two-of-two action impossible to delete.
insert into public.family_authorizations (
  id, family_id, action, target_user, state, approved_at, created_by)
values ('f6000000-0000-0000-0000-0000000000a1', 'f5000000-0000-0000-0000-000000000005',
        'claim_same_email', 'a0000000-0000-0000-0000-000000000008', 'approved', now(),
        'a0000000-0000-0000-0000-000000000007');

insert into public.family_authorization_approvals
  (authorization_id, family_id, user_id, key_fingerprint, signature)
values
  ('f6000000-0000-0000-0000-0000000000a1', 'f5000000-0000-0000-0000-000000000005',
   'a0000000-0000-0000-0000-000000000007', 's01a2-probe-key', repeat('c', 64)),
  ('f6000000-0000-0000-0000-0000000000a1', 'f5000000-0000-0000-0000-000000000005',
   'a0000000-0000-0000-0000-000000000008', 's01a2-probe-key', repeat('d', 64));

insert into public.deletion_jobs (family_id, family_fingerprint, receipt_code, state)
values ('f5000000-0000-0000-0000-000000000005', repeat('a', 64), repeat('b', 64), 'running');

select set_config('app.family_deletion', 'f5000000-0000-0000-0000-000000000005', true);

select extensions.lives_ok(
  $$delete from public.family_authorizations
     where id = 'f6000000-0000-0000-0000-0000000000a1'$$,
  'a running purge removes an authorisation and the approvals that name it');

select extensions.is(
  (select count(*)::int from public.family_authorization_approvals
    where authorization_id = 'f6000000-0000-0000-0000-0000000000a1'),
  0,
  'and the approvals went with it rather than blocking the purge');

select set_config('app.family_deletion', '', true);

select * from extensions.finish();
rollback;