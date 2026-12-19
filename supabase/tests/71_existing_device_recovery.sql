-- 71 — KB-S0-4A4: self-service recovery is continuity, not pairing
--
-- The parent issues a code through an authenticated family-scoped RPC. The code names
-- one existing row, and the device must present the same install_id. No path adopts a
-- row by install_id, creates a second row, or clears the policy/history owned by it.
begin;

create extension if not exists pgtap with schema extensions;
grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

insert into auth.users (id, email, email_confirmed_at) values
  ('d7100000-0000-0000-0000-000000000001', 'w71-owner@example.test', now()),
  ('d7100000-0000-0000-0000-000000000002', 'w71-device@example.test', null),
  ('d7100000-0000-0000-0000-000000000003', 'w71-other-device@example.test', null),
  ('d7100000-0000-0000-0000-000000000004', 'w71-other-owner@example.test', now());
insert into public.users (id, display_name)
select id, 'w71 fixture' from auth.users where id::text like 'd7100000-%';

insert into public.families (id, name, created_by, timezone) values
  ('d7200000-0000-0000-0000-000000000001', 'Recovery House',
   'd7100000-0000-0000-0000-000000000001', 'UTC'),
  ('d7200000-0000-0000-0000-000000000002', 'Other House',
   'd7100000-0000-0000-0000-000000000004', 'UTC');
insert into public.family_memberships (family_id, user_id, role, status) values
  ('d7200000-0000-0000-0000-000000000001', 'd7100000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('d7200000-0000-0000-0000-000000000002', 'd7100000-0000-0000-0000-000000000004', 'owner', 'active');
insert into public.devices (
  id, family_id, user_id, nickname, model, public_key_pem, key_fingerprint,
  enrollment_state, policy_state, last_policy_revision, install_id)
values
  ('d7300000-0000-0000-0000-000000000001', 'd7200000-0000-0000-0000-000000000001',
   'd7100000-0000-0000-0000-000000000002', 'Recovery phone', 'Model W71',
   'old-key-w71', 'old-fingerprint-w71', 'active', 'active', 7, 'install-w71-a'),
  ('d7300000-0000-0000-0000-000000000002', 'd7200000-0000-0000-0000-000000000002',
   'd7100000-0000-0000-0000-000000000003', 'Other phone', 'Model W71B',
   'other-key-w71', 'other-fingerprint-w71', 'active', 'active', 9, 'install-w71-b');

select extensions.plan(21);

-- The ordinary parent path is authenticated and family-scoped; an API role has no table
-- write/read door to the authorization rows.
select extensions.ok(
  has_function_privilege('authenticated',
    'public.rpc_create_device_recovery_code_v1(uuid,uuid,integer,boolean)', 'execute'),
  'authenticated parents may issue the narrow recovery RPC');
select extensions.ok(
  not has_table_privilege('authenticated', 'public.device_recovery_authorizations', 'select'),
  'the recovery table is not a client read path');
select extensions.ok(
  not has_function_privilege('anon',
    'public.rpc_create_device_recovery_code_v1(uuid,uuid,integer,boolean)', 'execute'),
  'anonymous callers cannot issue parent recovery codes');

set local request.jwt.claims =
  '{"sub":"d7100000-0000-0000-0000-000000000001","role":"authenticated"}';

create temp table w71_first as
select public.rpc_create_device_recovery_code_v1(
  'd7200000-0000-0000-0000-000000000001',
  'd7300000-0000-0000-0000-000000000001', 15, false) as body;

select extensions.is(
  (select body ->> 'device_id' from w71_first),
  'd7300000-0000-0000-0000-000000000001',
  'the issued code names the selected existing device');
select extensions.is(
  (select body ->> 'family_id' from w71_first),
  'd7200000-0000-0000-0000-000000000001',
  'the issued code names the selected family');
select extensions.is(
  (select body ->> 'model' from w71_first), 'Model W71',
  'the response shows the selected device model');
select extensions.is(
  (select body ->> 'nickname' from w71_first), 'Recovery phone',
  'the response shows the selected device nickname');
select extensions.is(
  (select body ->> 'reused' from w71_first), 'false',
  'the first issuance is not marked reused');

-- Repeating the normal action returns the same valid bearer code and does not add a row.
create temp table w71_reused as
select public.rpc_create_device_recovery_code_v1(
  'd7200000-0000-0000-0000-000000000001',
  'd7300000-0000-0000-0000-000000000001', 15, false) as body;
select extensions.is(
  (select body ->> 'code' from w71_reused), (select body ->> 'code' from w71_first),
  'a repeated request reuses the existing unconsumed code');
select extensions.is(
  (select body ->> 'reused' from w71_reused), 'true',
  'a repeated request is explicit about reuse');
select extensions.is(
  (select count(*)::int from public.device_recovery_authorizations
    where device_id = 'd7300000-0000-0000-0000-000000000001'), 1,
  'reuse does not mint a second authorization');

-- Replacement is explicit and leaves a revocation and successor trail.
create temp table w71_replaced as
select public.rpc_create_device_recovery_code_v1(
  'd7200000-0000-0000-0000-000000000001',
  'd7300000-0000-0000-0000-000000000001', 15, true) as body;
select extensions.isnt(
  (select body ->> 'code' from w71_replaced), (select body ->> 'code' from w71_first),
  'replacement creates a different code');
select extensions.ok(
  (select revoked_at is not null and superseded_by = (select id from public.device_recovery_authorizations
      where code_hash = encode(extensions.digest((select body ->> 'code' from w71_replaced), 'sha256'), 'hex'))
    from public.device_recovery_authorizations
    where code_hash = encode(extensions.digest((select body ->> 'code' from w71_first), 'sha256'), 'hex')),
  'replacement revokes the old row and points it at the successor');

-- A code from this family cannot be used with another family's install_id, even though the
-- consuming caller is an authenticated device. This proves install_id is continuity evidence,
-- never a row-adoption selector.
set local request.jwt.claims =
  '{"sub":"d7100000-0000-0000-0000-000000000002","role":"authenticated"}';
select extensions.throws_ok(
  format($$select public.rpc_consume_device_recovery_v1(%L, 'Recovered',
    '-----BEGIN PUBLIC KEY-----new-key-----END PUBLIC KEY-----',
    'new-fingerprint-w71', 'install-w71-b')$$,
    (select body ->> 'code' from w71_replaced)),
  'PT409', 'CONFLICT_STATE',
  'a code cannot cross the selected device or family via install_id');

-- The exact install_id consumes the code. Policy state, revision, device id and family are
-- not re-enrollment fields and remain unchanged; only the new key/session identity is bound.
select public.rpc_consume_device_recovery_v1(
  (select body ->> 'code' from w71_replaced), 'Recovered phone',
  '-----BEGIN PUBLIC KEY-----new-key-----END PUBLIC KEY-----',
  'new-fingerprint-w71', 'install-w71-a');
select extensions.is(
  (select count(*)::int from public.devices
    where id = 'd7300000-0000-0000-0000-000000000001'), 1,
  'recovery keeps exactly the existing device row');
select extensions.is(
  (select family_id::text || ':' || policy_state || ':' || last_policy_revision::text
     from public.devices where id = 'd7300000-0000-0000-0000-000000000001'),
  'd7200000-0000-0000-0000-000000000001:active:7',
  'recovery preserves family and active policy revision');
select extensions.is(
  (select nickname from public.devices where id = 'd7300000-0000-0000-0000-000000000001'),
  'Recovered phone',
  'recovery may update the displayed nickname without replacing the row');
select extensions.is(
  (select consumed_at is not null from public.device_recovery_authorizations
    where code_hash = encode(extensions.digest((select body ->> 'code' from w71_replaced), 'sha256'), 'hex')),
  true,
  'successful recovery consumes the authorization exactly once');

select extensions.throws_ok(
  format($$select public.rpc_consume_device_recovery_v1(%L, 'Again',
    '-----BEGIN PUBLIC KEY-----another-key-----END PUBLIC KEY-----',
    'another-fingerprint-w71', 'install-w71-a')$$,
    (select body ->> 'code' from w71_replaced)),
  'PT410', 'EXPIRED',
  'a consumed recovery code cannot be replayed');
select extensions.ok(
  exists (select 1 from public.audit_log
    where family_id = 'd7200000-0000-0000-0000-000000000001'
      and action in ('CREATE_DEVICE_RECOVERY_CODE', 'RECOVER_DEVICE')),
  'issuance and consumption are audit logged');

-- Expiry is checked at consumption rather than by trusting the portal cookie.
set local request.jwt.claims =
  '{"sub":"d7100000-0000-0000-0000-000000000001","role":"authenticated"}';
create temp table w71_expired as
select public.rpc_create_device_recovery_code_v1(
  'd7200000-0000-0000-0000-000000000001',
  'd7300000-0000-0000-0000-000000000001', 5, false) as body;
update public.device_recovery_authorizations
set expires_at = now() - interval '1 second'
where code_hash = encode(extensions.digest((select body ->> 'code' from w71_expired), 'sha256'), 'hex');
set local request.jwt.claims =
  '{"sub":"d7100000-0000-0000-0000-000000000002","role":"authenticated"}';
select extensions.throws_ok(
  format($$select public.rpc_consume_device_recovery_v1(%L, 'Expired',
    '-----BEGIN PUBLIC KEY-----expired-key-----END PUBLIC KEY-----',
    'expired-fingerprint-w71', 'install-w71-a')$$,
    (select body ->> 'code' from w71_expired)),
  'PT410', 'EXPIRED',
  'an expired code is refused even with the exact install_id');

rollback;
