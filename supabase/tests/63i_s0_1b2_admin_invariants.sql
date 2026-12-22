-- pgTAP for the three admin invariants this card owns (S0-1B2, continued):
-- write-once break-glass seeds, 2-of-2 unenroll authorizations, last-owner guard.
-- Self-contained: it creates its own household, approvals and seed, and rolls back.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(33);

-- ---------------------------------------------------------------------------
-- Fixtures: one household with an owner, a second owner, a viewer, a phone, and
-- two registered custody keys. The host KEK is a row, as in production.
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('a9000000-0000-0000-0000-000000000001'),
  ('a9000000-0000-0000-0000-000000000002'),
  ('a9000000-0000-0000-0000-000000000003'),
  ('a9000000-0000-0000-0000-000000000004')
on conflict (id) do nothing;

insert into public.users (id, display_name) values
  ('a9000000-0000-0000-0000-000000000001', 'Invariant Owner'),
  ('a9000000-0000-0000-0000-000000000002', 'Invariant Parent'),
  ('a9000000-0000-0000-0000-000000000003', 'Invariant Viewer'),
  ('a9000000-0000-0000-0000-000000000004', 'Invariant Phone')
on conflict (id) do nothing;

insert into public.families (id, name, created_by) values
  ('a9200000-0000-0000-0000-000000000001', 'Invariant House',
   'a9000000-0000-0000-0000-000000000001'),
  ('a9200000-0000-0000-0000-000000000002', 'Invariant Other House',
   'a9000000-0000-0000-0000-000000000001')
on conflict (id) do nothing;

insert into public.family_memberships (family_id, user_id, role, status) values
  ('a9200000-0000-0000-0000-000000000001', 'a9000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('a9200000-0000-0000-0000-000000000001', 'a9000000-0000-0000-0000-000000000002', 'parent', 'active'),
  ('a9200000-0000-0000-0000-000000000001', 'a9000000-0000-0000-0000-000000000003', 'viewer', 'active')
on conflict (family_id, user_id) do nothing;

insert into public.devices (
  id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state, install_id
) values
  ('a9300000-0000-0000-0000-000000000001', 'a9200000-0000-0000-0000-000000000001',
   'a9000000-0000-0000-0000-000000000004', 'Invariant phone', 'k-inv', 'fp-inv', 'active',
   'install-inv')
on conflict (id) do nothing;

-- Two custody keys for two different parents: that is what "latched" means.
insert into public.family_parent_keys (family_id, user_id, key_fingerprint, public_key_pem) values
  ('a9200000-0000-0000-0000-000000000001', 'a9000000-0000-0000-0000-000000000001', 'kp-inv-a', 'pem-a'),
  ('a9200000-0000-0000-0000-000000000001', 'a9000000-0000-0000-0000-000000000002', 'kp-inv-b', 'pem-b')
on conflict do nothing;

insert into public.host_secrets (name, secret)
values ('breakglass_kek', 'invariant-breakglass-kek-0123456789ab')
on conflict (name) do update set secret = excluded.secret;

-- ===========================================================================
-- 1. Break-glass: written once, never deleted, never truncated, revocable
-- ===========================================================================
set local role authenticated;
set local request.jwt.claims = '{"sub":"a9000000-0000-0000-0000-000000000004","role":"authenticated"}';

select extensions.is(
  (public.rpc_register_breakglass_seed_v1(
     translate(replace(encode(extensions.digest('inv-seed', 'sha256'), 'base64'), chr(10), ''), '+/', '-_'))
  ) ->> 'registered',
  'true',
  'the phone registers its break-glass seed once');

reset role;

select extensions.is(
  (select key_fingerprint from public.device_breakglass_keys
    where device_id = 'a9300000-0000-0000-0000-000000000001'),
  'fp-inv',
  'the seed row remembers the device key it was sealed under');

select extensions.is(
  (select string_agg(tgname || ':' || tgenabled::text, ',' order by tgname) from pg_trigger
    where tgrelid = 'public.device_breakglass_keys'::regclass and not tgisinternal),
  'device_breakglass_keys_no_truncate:A,device_breakglass_keys_write_once:A',
  'both guards are ENABLE ALWAYS: a restore cannot rewrite or truncate a seed either');

select extensions.throws_ok(
  $$update public.device_breakglass_keys set rotated_at = now()
     where device_id = 'a9300000-0000-0000-0000-000000000001'$$,
  'PT403', 'BREAKGLASS_SEED_LOCKED',
  'a seed cannot be rewritten behind the function that owns the rule');

select extensions.throws_ok(
  $$delete from public.device_breakglass_keys
     where device_id = 'a9300000-0000-0000-0000-000000000001'$$,
  'PT403', 'BREAKGLASS_SEED_LOCKED',
  'nor deleted and re-inserted as a "second" write');

select extensions.throws_ok(
  $$truncate public.device_breakglass_keys$$,
  'PT403', 'BREAKGLASS_SEED_LOCKED',
  'nor truncated away');

select extensions.throws_ok(
  $$insert into public.device_breakglass_keys (device_id, family_id, seed_ciphertext)
    values ('a9300000-0000-0000-0000-000000000001',
            'a9200000-0000-0000-0000-000000000001', 'x'::bytea)$$,
  '23505', null,
  'one seed per device, enforced by the key');

-- Revocation is the sanctioned way to retire a seed, and it keeps the evidence.
set local role authenticated;
set local request.jwt.claims = '{"sub":"a9000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  public.rpc_revoke_breakglass_seed_v1(
    'a9300000-0000-0000-0000-000000000001', 'device_lost') ->> 'revoked',
  'true',
  'a parent revokes a lost phone''s seed');

reset role;

select extensions.is(
  (select count(*)::int from public.device_breakglass_keys
    where device_id = 'a9300000-0000-0000-0000-000000000001'
      and revoked_at is not null and revoked_reason = 'device_lost'
      and seed_ciphertext is not null),
  1,
  'the row stays, marked, with its ciphertext and reason kept for the audit trail');

select extensions.is(
  (select detail ->> 'reason' from public.audit_log
    where family_id = 'a9200000-0000-0000-0000-000000000001'
      and action = 'BREAKGLASS_SEED_REVOKED'
    order by created_at desc limit 1),
  'device_lost',
  'and the revocation is in the household audit chain');

set local role authenticated;
set local request.jwt.claims = '{"sub":"a9000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_derive_breakglass_code_v1(
      'a9300000-0000-0000-0000-000000000001', 'dns_pause_15m')$$,
  'PT409', 'CONFLICT_STATE',
  'a revoked seed derives no codes');

select extensions.throws_ok(
  $$select public.rpc_revoke_breakglass_seed_v1(
      'a9300000-0000-0000-0000-000000000001', 'again')$$,
  'PT409', 'CONFLICT_STATE',
  'and a revocation cannot be repeated');

reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"a9000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_revoke_breakglass_seed_v1(
      'a9300000-0000-0000-0000-000000000001', 'nope')$$,
  'PT403', 'FORBIDDEN',
  'a viewer cannot revoke a seed');

reset role;

-- ===========================================================================
-- 2. Unenroll: state = approved is only a claim; two distinct keys are counted
-- ===========================================================================
insert into public.family_authorizations (
  id, family_id, action, target_device, state, approved_at, created_by)
values
  ('a9400000-0000-0000-0000-000000000001', 'a9200000-0000-0000-0000-000000000001',
   'unenroll', 'a9300000-0000-0000-0000-000000000001', 'approved', now(),
   'a9000000-0000-0000-0000-000000000001'),
  ('a9400000-0000-0000-0000-000000000002', 'a9200000-0000-0000-0000-000000000001',
   'unenroll', 'a9300000-0000-0000-0000-000000000001', 'approved', now(),
   'a9000000-0000-0000-0000-000000000001'),
  ('a9400000-0000-0000-0000-000000000003', 'a9200000-0000-0000-0000-000000000001',
   'unenroll', 'a9300000-0000-0000-0000-000000000001', 'pending', null,
   'a9000000-0000-0000-0000-000000000001');

-- One approval only.
insert into public.family_authorization_approvals
  (authorization_id, family_id, user_id, key_fingerprint, signature)
values ('a9400000-0000-0000-0000-000000000001', 'a9200000-0000-0000-0000-000000000001',
        'a9000000-0000-0000-0000-000000000001', 'kp-inv-a', repeat('a', 64));

select extensions.is(
  public.pd_take_two_of_two('a9200000-0000-0000-0000-000000000001', 'unenroll', null,
                            'a9300000-0000-0000-0000-000000000001')::text,
  null,
  'one approval is not enough, even when the row says approved');

select extensions.is(
  (select state from public.family_authorizations
    where id = 'a9400000-0000-0000-0000-000000000001'),
  'approved',
  'and the refused take did not consume it');

-- Two people, but one key: the second row carries the same fingerprint.
insert into public.family_authorization_approvals
  (authorization_id, family_id, user_id, key_fingerprint, signature)
values ('a9400000-0000-0000-0000-000000000002', 'a9200000-0000-0000-0000-000000000001',
        'a9000000-0000-0000-0000-000000000001', 'kp-inv-a', repeat('a', 64));

insert into public.family_authorization_approvals
  (authorization_id, family_id, user_id, key_fingerprint, signature)
values ('a9400000-0000-0000-0000-000000000002', 'a9200000-0000-0000-0000-000000000001',
        'a9000000-0000-0000-0000-000000000002', 'kp-inv-a', repeat('b', 64));

select extensions.is(
  public.pd_take_two_of_two('a9200000-0000-0000-0000-000000000001', 'unenroll', null,
                            'a9300000-0000-0000-0000-000000000001')::text,
  null,
  'two people signing with one key is one signature, not two');

-- Two distinct keys, but one of them is not registered as a custody key here.
insert into public.family_authorization_approvals
  (authorization_id, family_id, user_id, key_fingerprint, signature)
values ('a9400000-0000-0000-0000-000000000003', 'a9200000-0000-0000-0000-000000000001',
        'a9000000-0000-0000-0000-000000000001', 'kp-inv-a', repeat('a', 64));

select extensions.throws_ok(
  $$insert into public.family_authorization_approvals
      (authorization_id, family_id, user_id, key_fingerprint, signature)
    values ('a9400000-0000-0000-0000-000000000003', 'a9200000-0000-0000-0000-000000000001',
            'a9000000-0000-0000-0000-000000000001', 'kp-inv-a', repeat('c', 64))$$,
  '23505', null,
  'the same person cannot approve twice (primary key)');

-- Two distinct people, one registered key and one unregistered fingerprint.
insert into public.family_authorizations (
  id, family_id, action, target_device, state, approved_at, created_by)
values ('a9400000-0000-0000-0000-000000000004', 'a9200000-0000-0000-0000-000000000001',
        'unenroll', 'a9300000-0000-0000-0000-000000000001', 'approved', now(),
        'a9000000-0000-0000-0000-000000000001');

insert into public.family_authorization_approvals
  (authorization_id, family_id, user_id, key_fingerprint, signature)
values
  ('a9400000-0000-0000-0000-000000000004', 'a9200000-0000-0000-0000-000000000001',
   'a9000000-0000-0000-0000-000000000001', 'kp-inv-a', repeat('a', 64)),
  ('a9400000-0000-0000-0000-000000000004', 'a9200000-0000-0000-0000-000000000001',
   'a9000000-0000-0000-0000-000000000002', 'kp-not-registered', repeat('b', 64));

select extensions.is(
  public.pd_take_two_of_two('a9200000-0000-0000-0000-000000000001', 'unenroll', null,
                            'a9300000-0000-0000-0000-000000000001')::text,
  null,
  'an approval by a key that is not an active custody key does not count');

-- Two distinct people, two distinct registered keys: this is the real thing.
insert into public.family_authorizations (
  id, family_id, action, target_device, state, approved_at, created_by)
values ('a9400000-0000-0000-0000-000000000005', 'a9200000-0000-0000-0000-000000000001',
        'unenroll', 'a9300000-0000-0000-0000-000000000001', 'approved', now(),
        'a9000000-0000-0000-0000-000000000001');

insert into public.family_authorization_approvals
  (authorization_id, family_id, user_id, key_fingerprint, signature)
values
  ('a9400000-0000-0000-0000-000000000005', 'a9200000-0000-0000-0000-000000000001',
   'a9000000-0000-0000-0000-000000000001', 'kp-inv-a', repeat('a', 64)),
  ('a9400000-0000-0000-0000-000000000005', 'a9200000-0000-0000-0000-000000000001',
   'a9000000-0000-0000-0000-000000000002', 'kp-inv-b', repeat('b', 64));

select extensions.isnt(
  public.pd_take_two_of_two('a9200000-0000-0000-0000-000000000001', 'unenroll', null,
                            'a9300000-0000-0000-0000-000000000001')::text,
  null,
  'two distinct people with two distinct custody keys consume it');

select extensions.is(
  (select state from public.family_authorizations
    where id = 'a9400000-0000-0000-0000-000000000005'),
  'consumed',
  'and the authorization is marked consumed');

select extensions.is(
  public.pd_take_two_of_two('a9200000-0000-0000-0000-000000000001', 'unenroll', null,
                            'a9300000-0000-0000-0000-000000000001')::text,
  null,
  'it is single use: the second take finds nothing');

-- A retired custody key stops counting, even if its approval is on file.
insert into public.family_authorizations (
  id, family_id, action, target_device, state, approved_at, created_by)
values ('a9400000-0000-0000-0000-000000000006', 'a9200000-0000-0000-0000-000000000001',
        'unenroll', 'a9300000-0000-0000-0000-000000000001', 'approved', now(),
        'a9000000-0000-0000-0000-000000000001');

insert into public.family_authorization_approvals
  (authorization_id, family_id, user_id, key_fingerprint, signature)
values
  ('a9400000-0000-0000-0000-000000000006', 'a9200000-0000-0000-0000-000000000001',
   'a9000000-0000-0000-0000-000000000001', 'kp-inv-a', repeat('a', 64)),
  ('a9400000-0000-0000-0000-000000000006', 'a9200000-0000-0000-0000-000000000001',
   'a9000000-0000-0000-0000-000000000002', 'kp-inv-b', repeat('b', 64));

update public.family_parent_keys set status = 'retired'
 where family_id = 'a9200000-0000-0000-0000-000000000001'
   and key_fingerprint = 'kp-inv-b';

select extensions.is(
  public.pd_take_two_of_two('a9200000-0000-0000-0000-000000000001', 'unenroll', null,
                            'a9300000-0000-0000-0000-000000000001')::text,
  null,
  'a retired custody key no longer counts');

-- ===========================================================================
-- 3. Last owner: no delete, no demote, no move, no replica bypass
-- ===========================================================================
select extensions.is(
  (select tgenabled from pg_trigger
    where tgname = 'family_memberships_last_owner'
      and tgrelid = 'public.family_memberships'::regclass),
  'A',
  'the last-owner guard is ENABLE ALWAYS, so a replica cannot bypass it');

select extensions.throws_ok(
  $$delete from public.family_memberships
     where family_id = 'a9200000-0000-0000-0000-000000000001'
       and user_id = 'a9000000-0000-0000-0000-000000000001'$$,
  'PT409', 'LAST_OWNER',
  'the last active owner cannot be deleted');

select extensions.throws_ok(
  $$update public.family_memberships set role = 'parent'
     where family_id = 'a9200000-0000-0000-0000-000000000001'
       and user_id = 'a9000000-0000-0000-0000-000000000001'$$,
  'PT409', 'LAST_OWNER',
  'nor demoted');

select extensions.lives_ok(
  $$delete from public.family_memberships
     where family_id = 'a9200000-0000-0000-0000-000000000001'
       and user_id = 'a9000000-0000-0000-0000-000000000003'$$,
  'a viewer can still be removed: the guard is about the owner, not every row');

insert into public.family_memberships (family_id, user_id, role, status)
values ('a9200000-0000-0000-0000-000000000001', 'a9000000-0000-0000-0000-000000000002',
        'owner', 'active')
on conflict (family_id, user_id) do update set role = 'owner';

select extensions.lives_ok(
  $$update public.family_memberships set role = 'parent'
     where family_id = 'a9200000-0000-0000-0000-000000000001'
       and user_id = 'a9000000-0000-0000-0000-000000000001'$$,
  'one of two owners may be demoted');

select extensions.throws_ok(
  $$update public.family_memberships set role = 'parent'
     where family_id = 'a9200000-0000-0000-0000-000000000001'
       and user_id = 'a9000000-0000-0000-0000-000000000002'$$,
  'PT409', 'LAST_OWNER',
  'but the remaining one may not');

set local session_replication_role = replica;
select extensions.throws_ok(
  $$update public.family_memberships set role = 'parent'
     where family_id = 'a9200000-0000-0000-0000-000000000001'
       and user_id = 'a9000000-0000-0000-0000-000000000002'$$,
  'PT409', 'LAST_OWNER',
  'a replica-mode session cannot demote the last owner either');
reset session_replication_role;

select extensions.throws_ok(
  $$update public.family_memberships
       set family_id = 'a9200000-0000-0000-0000-000000000002'
     where family_id = 'a9200000-0000-0000-0000-000000000001'
       and user_id = 'a9000000-0000-0000-0000-000000000002'$$,
  'PT409', 'LAST_OWNER',
  'moving the last owner to another household is the same removal, and is refused');

select extensions.is(
  (select count(*)::int from public.family_memberships
    where family_id = 'a9200000-0000-0000-0000-000000000001'
      and role = 'owner' and status = 'active'),
  1,
  'the household still has its owner after all the refusals');

insert into public.family_memberships (family_id, user_id, role, status)
values ('a9200000-0000-0000-0000-000000000001', 'a9000000-0000-0000-0000-000000000003',
        'viewer', 'active')
on conflict (family_id, user_id) do update set role = 'viewer';

select extensions.lives_ok(
  $$update public.family_memberships
       set family_id = 'a9200000-0000-0000-0000-000000000002'
     where family_id = 'a9200000-0000-0000-0000-000000000001'
       and user_id = 'a9000000-0000-0000-0000-000000000003'$$,
  'a non-owner row can still move between households');

-- The household purge is not the guard's business: an authorised running deletion
-- job takes the memberships with the family.
insert into public.deletion_jobs (family_id, family_fingerprint, receipt_code, state)
values ('a9200000-0000-0000-0000-000000000002',
        encode(extensions.digest('a9200000-0000-0000-0000-000000000002', 'sha256'), 'hex'),
        encode(extensions.digest('invariant-receipt', 'sha256'), 'hex'), 'running');

select extensions.lives_ok(
  $$delete from public.families where id = 'a9200000-0000-0000-0000-000000000002'$$,
  'an authorised household purge still takes its memberships with it');

select * from extensions.finish();
rollback;
