-- 85 -- KB-S0-4A4 hardening: parent-authenticated recovery, audited refusals,
--        preservation of the device row, its policy, policy history and acks.
--
-- pgTAP: run with `npx supabase test db` or `tools/migrate/run.sh`.
--
-- This file is about what recovery must NOT do as much as what it must:
--   * it is issued only from a signed-in parent session (never service_role, never an
--     anonymous device session);
--   * it names one exact device, and a code cannot be spent on another;
--   * reusing it returns the same code, and replacing it revokes the old one;
--   * it never touches the device row's identity, its policy, its revisions or its
--     acknowledgements -- not even on the explicit transfer/reset path;
--   * every issuance, reuse, revoke, consumption and refusal is in the audit chain.
--
-- The identity is set with `request.jwt.claims` only (the convention of 71 and 40), so
-- the assertions below can still read the tables they are about; the door itself is
-- asserted separately with has_function_privilege.
begin;

create extension if not exists pgtap with schema extensions;
create extension if not exists pgcrypto with schema extensions;

select extensions.plan(61);

-- ---------------------------------------------------------------------------
-- Fixtures: one family with an owner, a parent, a phone, a policy with history
-- and an acknowledgement; a second family with its own phone.
-- ---------------------------------------------------------------------------
insert into auth.users (id, email, email_confirmed_at) values
  ('e0100000-0000-0000-0000-000000000001', 'w85-owner@example.test', now()),
  ('e0100000-0000-0000-0000-000000000002', 'w85-parent@example.test', now()),
  ('e0100000-0000-0000-0000-000000000003', 'w85-device@example.test', null),
  ('e0100000-0000-0000-0000-000000000004', 'w85-other-owner@example.test', now()),
  ('e0100000-0000-0000-0000-000000000005', 'w85-other-device@example.test', null);

insert into public.users (id, display_name)
select id, 'w85 fixture' from auth.users where id::text like 'e0100000-%';

insert into public.families (id, name, created_by, timezone) values
  ('e0200000-0000-0000-0000-000000000001', 'Recovery House',
   'e0100000-0000-0000-0000-000000000001', 'UTC'),
  ('e0200000-0000-0000-0000-000000000002', 'Other House',
   'e0100000-0000-0000-0000-000000000004', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('e0200000-0000-0000-0000-000000000001', 'e0100000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('e0200000-0000-0000-0000-000000000001', 'e0100000-0000-0000-0000-000000000002', 'parent', 'active'),
  ('e0200000-0000-0000-0000-000000000002', 'e0100000-0000-0000-0000-000000000004', 'owner', 'active');

insert into public.devices (
  id, family_id, user_id, nickname, model, public_key_pem, key_fingerprint,
  enrollment_state, policy_state, last_policy_revision, install_id)
values
  ('e0300000-0000-0000-0000-000000000001', 'e0200000-0000-0000-0000-000000000001',
   'e0100000-0000-0000-0000-000000000003', 'Recovery phone', 'Model W85',
   'old-key-w85', 'old-fingerprint-w85', 'active', 'active', 2, 'install-w85-a'),
  ('e0300000-0000-0000-0000-000000000002', 'e0200000-0000-0000-0000-000000000002',
   'e0100000-0000-0000-0000-000000000005', 'Other phone', 'Model W85B',
   'other-key-w85', 'other-fingerprint-w85', 'active', 'active', 1, 'install-w85-b');

-- A policy with two revisions and one acknowledgement, so "preserved" is a claim about
-- rows that exist rather than about empty tables.
insert into public.signing_keys (key_id, algorithm, public_key_pem, status)
select 'w85-key', 'Ed25519', 'test-public-key-w85', 'active'
 where not exists (select 1 from public.signing_keys where status = 'active');

insert into public.policies (family_id, device_id, current_revision, status, created_by)
values ('e0200000-0000-0000-0000-000000000001', 'e0300000-0000-0000-0000-000000000001',
        2, 'published', 'e0100000-0000-0000-0000-000000000001');

insert into public.policy_revisions
  (policy_id, family_id, device_id, revision, body, envelope, body_sha256,
   signature, signing_key_id, effective_from, published_by, published_at)
select p.id, p.family_id, p.device_id, r.revision,
       jsonb_build_object('rules', 'w85 revision ' || r.revision), '{}'::jsonb,
       repeat('b', 64), 'w85-signature',
       (select key_id from public.signing_keys where status = 'active' limit 1),
       now(), 'e0100000-0000-0000-0000-000000000001', now()
  from public.policies p
  cross join (values (1), (2)) as r(revision)
 where p.device_id = 'e0300000-0000-0000-0000-000000000001';

insert into public.policy_acknowledgements (family_id, device_id, revision, result, reason_code)
values ('e0200000-0000-0000-0000-000000000001', 'e0300000-0000-0000-0000-000000000001',
        2, 'applied', null);

-- One snapshot of everything recovery must preserve, taken before anything runs. The
-- columns a recovery is allowed to change are the session/key binding and display name.
create temp table w85_before as
select
  (select to_jsonb(d) - array['user_id', 'nickname', 'nickname_set_by', 'public_key_pem',
                              'key_fingerprint', 'enrollment_state', 'revoked_at',
                              'revoked_by', 'last_seen_at', 'app_version', 'os_version',
                              'timezone', 'model', 'info', 'device_key_algorithm']
     from public.devices d where d.id = 'e0300000-0000-0000-0000-000000000001') as device_identity,
  (select count(*)::int from public.devices) as devices,
  (select count(*)::int from public.policy_revisions
    where device_id = 'e0300000-0000-0000-0000-000000000001') as revisions,
  (select count(*)::int from public.policy_acknowledgements
    where device_id = 'e0300000-0000-0000-0000-000000000001') as acks,
  (select md5(string_agg(to_jsonb(r)::text, ',' order by r.revision))
     from public.policy_revisions r
    where r.device_id = 'e0300000-0000-0000-0000-000000000001') as revision_digest;

-- ---------------------------------------------------------------------------
-- The narrowest possible door: parent session only
-- ---------------------------------------------------------------------------
-- 1
select extensions.ok(
  has_function_privilege('authenticated',
    'public.rpc_create_device_recovery_code_v1(uuid,uuid,integer,boolean)', 'execute'),
  'a parent session may issue a recovery code');
-- 2
select extensions.ok(
  not has_function_privilege('anon',
    'public.rpc_create_device_recovery_code_v1(uuid,uuid,integer,boolean)', 'execute'),
  'anon cannot issue a recovery code');
-- 3
select extensions.ok(
  not has_function_privilege('service_role',
    'public.rpc_create_device_recovery_code_v1(uuid,uuid,integer,boolean)', 'execute'),
  'service_role has no execute on issuance -- the requirement is enforced, not implied');
-- 4
select extensions.ok(
  not has_function_privilege('service_role',
    'public.rpc_consume_device_recovery_v2(text,text,text,text,text)', 'execute'),
  'service_role has no execute on consumption either');
-- 5
select extensions.ok(
  not has_table_privilege('authenticated', 'public.device_recovery_authorizations', 'select'),
  'the code store is not a client read path');
-- 6
select extensions.ok(
  exists (select 1 from pg_indexes
           where schemaname = 'public'
             and indexname = 'device_recovery_authorizations_one_open'),
  'one live code per device is a unique index, not only an RPC convention');

-- ---------------------------------------------------------------------------
-- Exact-device selection: only a member of that family may issue
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"e0100000-0000-0000-0000-000000000004","role":"authenticated"}';

-- 7
select extensions.throws_ok(
  $$select public.rpc_create_device_recovery_code_v1(
      'e0200000-0000-0000-0000-000000000002',
      'e0300000-0000-0000-0000-000000000001', 15, false)$$,
  'PT404', 'NOT_FOUND',
  'another household cannot issue a code for this device, even naming its own family');

set local request.jwt.claims = '{"sub":"e0100000-0000-0000-0000-000000000001","role":"authenticated"}';

-- 8
select extensions.throws_ok(
  $$select public.rpc_create_device_recovery_code_v1(
      'e0200000-0000-0000-0000-000000000001',
      'e0300000-0000-0000-0000-000000000002', 15, false)$$,
  'PT404', 'NOT_FOUND',
  'a device from another family is not found through this family');

-- An anonymous device session cannot issue, whatever account it holds.
set local request.jwt.claims = '{"sub":"e0100000-0000-0000-0000-000000000003","role":"authenticated","is_anonymous":true}';

-- 9
select extensions.throws_ok(
  $$select public.rpc_create_device_recovery_code_v1(
      'e0200000-0000-0000-0000-000000000001',
      'e0300000-0000-0000-0000-000000000001', 15, false)$$,
  'PT403', 'FORBIDDEN',
  'an anonymous device session cannot issue a recovery code');

set local request.jwt.claims = '{"sub":"e0100000-0000-0000-0000-000000000001","role":"authenticated"}';

create temp table w85_first as
select public.rpc_create_device_recovery_code_v1(
  'e0200000-0000-0000-0000-000000000001',
  'e0300000-0000-0000-0000-000000000001', 15, false) as body;

-- 10
select extensions.is(
  (select body ->> 'device_id' from w85_first), 'e0300000-0000-0000-0000-000000000001',
  'the issued code names the selected existing device');

-- ---------------------------------------------------------------------------
-- Idempotent issuance: the same live code comes back, with its TTL
-- ---------------------------------------------------------------------------
create temp table w85_second as
select public.rpc_create_device_recovery_code_v1(
  'e0200000-0000-0000-0000-000000000001',
  'e0300000-0000-0000-0000-000000000001', 15, false) as body;

-- 11
select extensions.is(
  (select body ->> 'code' from w85_second), (select body ->> 'code' from w85_first),
  'a repeated request returns the same unconsumed code');
-- 12
select extensions.is(
  (select body ->> 'reused' from w85_second), 'true', 'and says it was reused');
-- 13
select extensions.is(
  (select body ->> 'recovery_id' from w85_second), (select body ->> 'recovery_id' from w85_first),
  'the reused answer names the same recovery row');
-- 14
select extensions.ok(
  (select (body ->> 'seconds_remaining')::int from w85_second) between 1 and 900,
  'the reused answer carries the remaining TTL');
-- 15
select extensions.is(
  (select count(*)::int from public.device_recovery_authorizations
    where device_id = 'e0300000-0000-0000-0000-000000000001'),
  1, 'repeated issuance did not mint a second authorization');

-- ---------------------------------------------------------------------------
-- Explicit supersession, then an explicit revoke
-- ---------------------------------------------------------------------------
create temp table w85_replaced as
select public.rpc_create_device_recovery_code_v1(
  'e0200000-0000-0000-0000-000000000001',
  'e0300000-0000-0000-0000-000000000001', 15, true) as body;

-- 16
select extensions.isnt(
  (select body ->> 'code' from w85_replaced), (select body ->> 'code' from w85_first),
  'replacement mints a different code');
-- 17
select extensions.ok(
  (select revoked_at is not null and superseded_by = (select id from public.device_recovery_authorizations
      where code_hash = encode(extensions.digest((select body ->> 'code' from w85_replaced), 'sha256'), 'hex'))
     from public.device_recovery_authorizations
    where code_hash = encode(extensions.digest((select body ->> 'code' from w85_first), 'sha256'), 'hex')),
  'the replaced code is revoked and linked to its successor');
-- 18
select extensions.ok(
  exists (select 1 from public.audit_log
           where family_id = 'e0200000-0000-0000-0000-000000000001'
             and action = 'REVOKE_DEVICE_RECOVERY_CODE'
             and detail ->> 'reason' = 'superseded'),
  'supersession is audited with its reason');
-- 19
select extensions.ok(
  exists (select 1 from public.audit_log
           where family_id = 'e0200000-0000-0000-0000-000000000001'
             and action = 'REUSE_DEVICE_RECOVERY_CODE'),
  'reuse is audited as its own event');

create temp table w85_revoked as
select public.rpc_revoke_device_recovery_code_v1(
  'e0200000-0000-0000-0000-000000000001',
  'e0300000-0000-0000-0000-000000000001', 'parent asked to revoke') as body;

-- 20
select extensions.is(
  (select (body ->> 'revoked')::int from w85_revoked), 1,
  'an explicit revoke retires the live code without minting another');

-- ---------------------------------------------------------------------------
-- A revoked code is refused, and the refusal is remembered
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"e0100000-0000-0000-0000-000000000003","role":"authenticated"}';

-- 21
select extensions.is(
  public.rpc_consume_device_recovery_v2(
    (select body ->> 'code' from w85_replaced), 'Revoked attempt',
    '-----BEGIN PUBLIC KEY-----revoked-key-----END PUBLIC KEY-----',
    'revoked-fingerprint-w85', 'install-w85-a') ->> 'reason',
  'revoked', 'a revoked code is refused with its reason');
-- 22
select extensions.ok(
  exists (select 1 from public.audit_log
           where family_id = 'e0200000-0000-0000-0000-000000000001'
             and action = 'RECOVER_DEVICE_REJECTED'
             and target_id = 'e0300000-0000-0000-0000-000000000001'
             and detail ->> 'reason' = 'revoked'
             and detail ->> 'recovery_id' = (select body ->> 'recovery_id' from w85_replaced)),
  'the refusal is audited with family, device, code id and reason');
-- 23
select extensions.is(
  (select count(*)::int from public.devices
    where id = 'e0300000-0000-0000-0000-000000000001'), 1,
  'a refused code changes no device row');

-- An expired code: mint one as the parent, then move its expiry into the past.
set local request.jwt.claims = '{"sub":"e0100000-0000-0000-0000-000000000001","role":"authenticated"}';
create temp table w85_expiring as
select public.rpc_create_device_recovery_code_v1(
  'e0200000-0000-0000-0000-000000000001',
  'e0300000-0000-0000-0000-000000000001', 5, false) as body;

update public.device_recovery_authorizations
   set expires_at = now() - interval '1 second'
 where code_hash = encode(extensions.digest((select body ->> 'code' from w85_expiring), 'sha256'), 'hex');

set local request.jwt.claims = '{"sub":"e0100000-0000-0000-0000-000000000003","role":"authenticated"}';

-- 24
select extensions.is(
  public.rpc_consume_device_recovery_v2(
    (select body ->> 'code' from w85_expiring), 'Expired attempt',
    '-----BEGIN PUBLIC KEY-----expired-key-----END PUBLIC KEY-----',
    'expired-fingerprint-w85', 'install-w85-a') ->> 'reason',
  'expired', 'an expired code is refused even with the exact install_id');

-- Issuance then retires the expired row (audited) instead of tripping the unique index.
set local request.jwt.claims = '{"sub":"e0100000-0000-0000-0000-000000000001","role":"authenticated"}';
create temp table w85_after_expiry as
select public.rpc_create_device_recovery_code_v1(
  'e0200000-0000-0000-0000-000000000001',
  'e0300000-0000-0000-0000-000000000001', 15, false) as body;

-- 25
select extensions.is(
  (select body ->> 'reused' from w85_after_expiry), 'false',
  'after the live code expired, issuance mints a new one');
-- 26
select extensions.ok(
  exists (select 1 from public.audit_log
           where family_id = 'e0200000-0000-0000-0000-000000000001'
             and action = 'REVOKE_DEVICE_RECOVERY_CODE'
             and detail ->> 'reason' = 'expired'),
  'the expired code is retired with an audit entry');

-- ---------------------------------------------------------------------------
-- Cross-family and ambiguous install_id: refused, audited, no adoption
-- ---------------------------------------------------------------------------
-- The other household's phone presents its install_id for this family's code.
set local request.jwt.claims = '{"sub":"e0100000-0000-0000-0000-000000000005","role":"authenticated"}';

-- 27
select extensions.is(
  public.rpc_consume_device_recovery_v2(
    (select body ->> 'code' from w85_after_expiry), 'Cross-family attempt',
    '-----BEGIN PUBLIC KEY-----cross-key-----END PUBLIC KEY-----',
    'cross-fingerprint-w85', 'install-w85-b') ->> 'reason',
  'cross_family_install_id',
  'a code cannot be spent from another family''s install_id');
-- 28
select extensions.ok(
  exists (select 1 from public.audit_log
           where family_id = 'e0200000-0000-0000-0000-000000000001'
             and action = 'RECOVER_DEVICE_REJECTED'
             and detail ->> 'reason' = 'cross_family_install_id'),
  'the cross-family refusal is audited');
-- 29
select extensions.is(
  (select family_id::text from public.devices where id = 'e0300000-0000-0000-0000-000000000002'),
  'e0200000-0000-0000-0000-000000000002',
  'the other family''s device row was not adopted or moved');
-- 30
select extensions.is(
  (select consumed_at is null from public.device_recovery_authorizations
    where id = (select (body ->> 'recovery_id')::uuid from w85_after_expiry)),
  true, 'a refused attempt does not consume the code');

-- A duplicate install_id in a third family makes any adoption ambiguous.
insert into auth.users (id, email) values ('e0100000-0000-0000-0000-000000000006', 'w85-dupe@example.test');
insert into public.users (id, display_name) values ('e0100000-0000-0000-0000-000000000006', 'w85 dupe');
insert into public.families (id, name, created_by) values
  ('e0200000-0000-0000-0000-000000000003', 'Duplicate House', 'e0100000-0000-0000-0000-000000000006');
insert into public.devices (id, family_id, nickname, public_key_pem, key_fingerprint,
                            enrollment_state, install_id)
values ('e0300000-0000-0000-0000-000000000003', 'e0200000-0000-0000-0000-000000000003',
        'Duplicate phone', 'dupe-key-w85', 'dupe-fingerprint-w85', 'active', 'install-w85-a');

set local request.jwt.claims = '{"sub":"e0100000-0000-0000-0000-000000000003","role":"authenticated"}';

-- 31
select extensions.is(
  public.rpc_consume_device_recovery_v2(
    (select body ->> 'code' from w85_after_expiry), 'Ambiguous attempt',
    '-----BEGIN PUBLIC KEY-----ambiguous-key-----END PUBLIC KEY-----',
    'ambiguous-fingerprint-w85', 'install-w85-a') ->> 'reason',
  'ambiguous_install_id',
  'an install_id that names two devices is refused, never resolved by picking one');
-- 32
select extensions.ok(
  exists (select 1 from public.audit_log
           where family_id = 'e0200000-0000-0000-0000-000000000001'
             and action = 'RECOVER_DEVICE_REJECTED'
             and detail ->> 'reason' = 'ambiguous_install_id'),
  'the ambiguous refusal is audited');

delete from public.devices where id = 'e0300000-0000-0000-0000-000000000003';

-- ---------------------------------------------------------------------------
-- The successful recovery, and what it must leave untouched
-- ---------------------------------------------------------------------------
-- 33
select extensions.is(
  public.rpc_consume_device_recovery_v2(
    (select body ->> 'code' from w85_after_expiry), 'Recovered phone',
    '-----BEGIN PUBLIC KEY-----new-key-----END PUBLIC KEY-----',
    'new-fingerprint-w85', 'install-w85-a') ->> 'ok',
  'true', 'the exact install_id consumes the code');
-- 34
select extensions.is(
  (select count(*)::int from public.devices
    where id = 'e0300000-0000-0000-0000-000000000001'), 1,
  'recovery keeps exactly the existing device row');
-- 35
select extensions.is(
  (select (to_jsonb(d) - array['user_id', 'nickname', 'nickname_set_by', 'public_key_pem',
                              'key_fingerprint', 'enrollment_state', 'revoked_at',
                              'revoked_by', 'last_seen_at', 'app_version', 'os_version',
                              'timezone', 'model', 'info', 'device_key_algorithm'])::text
     from public.devices d where d.id = 'e0300000-0000-0000-0000-000000000001'),
  (select device_identity::text from w85_before),
  'id, family, install_id, policy state and revision, child profile: all unchanged');
-- 36
select extensions.is(
  (select count(*)::int from public.devices), (select devices from w85_before),
  'no device row was added or removed');
-- 37
select extensions.is(
  (select count(*)::int from public.policy_revisions
    where device_id = 'e0300000-0000-0000-0000-000000000001'),
  (select revisions from w85_before), 'policy history is intact');
-- 38
select extensions.is(
  (select md5(string_agg(to_jsonb(r)::text, ',' order by r.revision))
     from public.policy_revisions r
    where r.device_id = 'e0300000-0000-0000-0000-000000000001'),
  (select revision_digest from w85_before),
  'every policy revision is byte-for-byte unchanged');
-- 39
select extensions.is(
  (select count(*)::int from public.policy_acknowledgements
    where device_id = 'e0300000-0000-0000-0000-000000000001'),
  (select acks from w85_before), 'acknowledgements are intact');
-- 40
select extensions.is(
  (select policy_state || ':' || last_policy_revision::text
     from public.devices where id = 'e0300000-0000-0000-0000-000000000001'),
  'active:2', 'the policy state and revision are reported back, not reset');
-- 41
select extensions.is(
  (select nickname from public.devices where id = 'e0300000-0000-0000-0000-000000000001'),
  'Recovered phone', 'only the display nickname follows the new enrollment');
-- 42
select extensions.is(
  (select consumed_at is not null from public.device_recovery_authorizations
    where id = (select (body ->> 'recovery_id')::uuid from w85_after_expiry)),
  true, 'the code is consumed exactly once');
-- 43
select extensions.is(
  public.rpc_consume_device_recovery_v2(
    (select body ->> 'code' from w85_after_expiry), 'Replay',
    '-----BEGIN PUBLIC KEY-----replay-key-----END PUBLIC KEY-----',
    'replay-fingerprint-w85', 'install-w85-a') ->> 'reason',
  'consumed', 'a consumed code cannot be replayed');
-- 44
select extensions.ok(
  exists (select 1 from public.audit_log
           where family_id = 'e0200000-0000-0000-0000-000000000001'
             and action = 'RECOVER_DEVICE'
             and detail ->> 'recovery_id' = (select body ->> 'recovery_id' from w85_after_expiry)),
  'consumption is audited against the code id');

-- ---------------------------------------------------------------------------
-- The code is bound to one device, not to a family
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"e0100000-0000-0000-0000-000000000001","role":"authenticated"}';
create temp table w85_bound as
select public.rpc_create_device_recovery_code_v1(
  'e0200000-0000-0000-0000-000000000001',
  'e0300000-0000-0000-0000-000000000001', 15, false) as body;

-- A second device in the same family, which must not be reachable with the first's code.
insert into auth.users (id, email) values ('e0100000-0000-0000-0000-000000000007', 'w85-sibling@example.test');
insert into public.users (id, display_name) values ('e0100000-0000-0000-0000-000000000007', 'w85 sibling');
insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint,
                            enrollment_state, install_id)
values ('e0300000-0000-0000-0000-000000000004', 'e0200000-0000-0000-0000-000000000001',
        'e0100000-0000-0000-0000-000000000007', 'Sibling phone', 'sibling-key-w85',
        'sibling-fingerprint-w85', 'active', 'install-w85-c');

set local request.jwt.claims = '{"sub":"e0100000-0000-0000-0000-000000000007","role":"authenticated"}';

-- 45
select extensions.is(
  public.rpc_consume_device_recovery_v2(
    (select body ->> 'code' from w85_bound), 'Sibling attempt',
    '-----BEGIN PUBLIC KEY-----sibling-new-key-----END PUBLIC KEY-----',
    'sibling-new-fingerprint-w85', 'install-w85-c') ->> 'reason',
  'ambiguous_install_id',
  'a code for one device cannot be spent from its sibling''s install_id');
-- 46
select extensions.is(
  (select key_fingerprint from public.devices where id = 'e0300000-0000-0000-0000-000000000004'),
  'sibling-fingerprint-w85', 'the sibling device is unchanged by the refused attempt');

-- A session that owns no device, presenting an identifier no row carries: the code names
-- a device this install is not.
insert into auth.users (id, email) values ('e0100000-0000-0000-0000-000000000008', 'w85-fresh@example.test');
insert into public.users (id, display_name) values ('e0100000-0000-0000-0000-000000000008', 'w85 fresh');
set local request.jwt.claims = '{"sub":"e0100000-0000-0000-0000-000000000008","role":"authenticated"}';

-- 47
select extensions.is(
  public.rpc_consume_device_recovery_v2(
    (select body ->> 'code' from w85_bound), 'Fresh attempt',
    '-----BEGIN PUBLIC KEY-----fresh-key-----END PUBLIC KEY-----',
    'fresh-fingerprint-w85', 'install-w85-fresh') ->> 'reason',
  'install_id_mismatch',
  'a fresh install with an unknown install_id is refused, not adopted');

-- 48: the caller already owns another device; re-binding would raise a raw 23505 after
-- the code was spent, so it is refused first with a reason.
set local request.jwt.claims = '{"sub":"e0100000-0000-0000-0000-000000000007","role":"authenticated"}';
select extensions.is(
  public.rpc_consume_device_recovery_v2(
    (select body ->> 'code' from w85_bound), 'Bound caller attempt',
    '-----BEGIN PUBLIC KEY-----bound-key-----END PUBLIC KEY-----',
    'bound-fingerprint-w85', 'install-w85-a') ->> 'reason',
  'caller_already_bound',
  'a caller already bound to another device is refused before the code is spent');

-- 49
set local request.jwt.claims = '{"sub":"e0100000-0000-0000-0000-000000000003","role":"authenticated"}';
select extensions.is(
  public.rpc_consume_device_recovery_v2(
    (select body ->> 'code' from w85_bound), 'Recovered again',
    '-----BEGIN PUBLIC KEY-----third-key-----END PUBLIC KEY-----',
    'third-fingerprint-w85', 'install-w85-a') ->> 'ok',
  'true', 'the refused attempts did not burn the code for its real device');
-- 50
select extensions.ok(
  (select count(*)::int from public.devices
    where id = 'e0300000-0000-0000-0000-000000000001'
      and family_id = 'e0200000-0000-0000-0000-000000000001') = 1,
  'the device is still one row in its own family after two recoveries');

-- ---------------------------------------------------------------------------
-- The transfer/reset path is separate and does not replace the row
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"e0100000-0000-0000-0000-000000000001","role":"authenticated"}';

-- 51
select extensions.ok(
  (select public.rpc_prepare_destructive_action_v1(
     'e0200000-0000-0000-0000-000000000001', 'reset_device',
     'e0300000-0000-0000-0000-000000000001', 300)) ? 'challenge_id' is not null,
  'reset is prepared as a separate co-signed action, not as part of recovery');
-- 52
select extensions.is(
  (select count(*)::int from public.devices
    where id = 'e0300000-0000-0000-0000-000000000001'), 1,
  'preparing a reset touches no device row');

-- ---------------------------------------------------------------------------
-- Grants, and the chain as a whole
-- ---------------------------------------------------------------------------
-- 53
select extensions.is(
  (select count(*)::int from pg_proc p
    where p.pronamespace = 'public'::regnamespace
      and p.proname in ('rpc_create_device_recovery_code_v1',
                        'rpc_revoke_device_recovery_code_v1',
                        'rpc_consume_device_recovery_v2')
      and exists (select 1 from aclexplode(p.proacl) a
                   where a.grantee = 0 and a.privilege_type = 'EXECUTE')),
  0, 'none of the recovery entry points carries PUBLIC execute');
-- 54
select extensions.ok(
  has_function_privilege('authenticated',
    'public.rpc_revoke_device_recovery_code_v1(uuid,uuid,text)', 'execute'),
  'a parent session may revoke');
-- 55
select extensions.ok(
  has_function_privilege('authenticated',
    'public.rpc_consume_device_recovery_v2(text,text,text,text,text)', 'execute'),
  'a device session may consume');
-- 56
select extensions.ok(
  (select count(*)::int from public.audit_log a
    where a.family_id = 'e0200000-0000-0000-0000-000000000001'
      and a.action in ('CREATE_DEVICE_RECOVERY_CODE', 'REUSE_DEVICE_RECOVERY_CODE',
                       'REVOKE_DEVICE_RECOVERY_CODE', 'RECOVER_DEVICE',
                       'RECOVER_DEVICE_REJECTED')) >= 9,
  'issuance, reuse, revoke, consumption and refusal are all in the chain');

-- ---------------------------------------------------------------------------
-- Negative controls: the rules above can fail
-- ---------------------------------------------------------------------------
-- 57
select extensions.is(
  public.rpc_consume_device_recovery_v2(
    'ZZZZZZZZ', 'Unknown', '-----BEGIN PUBLIC KEY-----unknown-key-----END PUBLIC KEY-----',
    'unknown-fingerprint-w85', 'install-w85-a') ->> 'code',
  'UNKNOWN_CODE', 'an unknown code is refused as unknown');
-- 58: an anonymous session gets an answer, not trust.
set local request.jwt.claims = '{"sub":"e0100000-0000-0000-0000-000000000005","role":"authenticated","is_anonymous":true}';
select extensions.is(
  public.rpc_consume_device_recovery_v2(
    'ZZZZZZZZ', 'Unknown', '-----BEGIN PUBLIC KEY-----unknown-key-----END PUBLIC KEY-----',
    'unknown-fingerprint-w85', 'install-w85-a') ->> 'code',
  'UNKNOWN_CODE', 'consumption by an anonymous session is answered, not trusted');
-- 59: the v1 entry point is untouched: it still raises rather than returning an envelope.
select extensions.throws_ok(
  $$select public.rpc_consume_device_recovery_v1('ZZZZZZZZ', 'Legacy',
      '-----BEGIN PUBLIC KEY-----legacy-key-----END PUBLIC KEY-----',
      'legacy-fingerprint-w85', 'install-w85-a')$$,
  'PT410', 'EXPIRED',
  'the v1 consume contract still raises PT410 for an unusable code');
-- 60: the preservation rule has teeth: a direct edit of an acknowledgement is refused.
select extensions.throws_ok(
  $$update public.policy_acknowledgements set result = 'rejected'
     where device_id = 'e0300000-0000-0000-0000-000000000001'$$,
  'PT403', 'APPEND_ONLY',
  'acknowledgements are append-only, so recovery could not have changed one silently');
-- 61
select extensions.is(
  (select count(*)::int from public.devices
    where id = 'e0300000-0000-0000-0000-000000000001'
      and family_id = 'e0200000-0000-0000-0000-000000000001'
      and install_id = 'install-w85-a'),
  1, 'the row still has its original id, family and install_id');

select * from extensions.finish();

rollback;
