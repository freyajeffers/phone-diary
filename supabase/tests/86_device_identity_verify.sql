-- 86 -- KB-S0-4A3: a phone can ask whether the device it remembers is still its own.
--
-- The verify RPC exists because a phone with a dead session had no way to tell an
-- expired sign-in from a removed device from a corrupt local record. It must answer
-- that question, and it must not become a back door: no adoption, no write, no row
-- named unless the caller presented both halves of that row's identity.
begin;

create extension if not exists pgtap with schema extensions;
grant usage on schema extensions to authenticated;

insert into auth.users (id, email, email_confirmed_at) values
  ('f6100000-0000-0000-0000-000000000001', 'w86-parent@example.test', now()),
  ('f6100000-0000-0000-0000-000000000002', 'w86-device@example.test', null),
  ('f6100000-0000-0000-0000-000000000003', 'w86-stranger@example.test', null),
  ('f6100000-0000-0000-0000-000000000004', 'w86-revoked@example.test', null),
  ('f6100000-0000-0000-0000-000000000005', 'w86-other-family@example.test', null);
insert into public.users (id, display_name)
select id, 'w86 fixture' from auth.users where id::text like 'f6100000-%';

insert into public.families (id, name, created_by, timezone) values
  ('f6200000-0000-0000-0000-000000000001', 'Verify House',
   'f6100000-0000-0000-0000-000000000001', 'UTC'),
  ('f6200000-0000-0000-0000-000000000002', 'Other Verify House',
   'f6100000-0000-0000-0000-000000000001', 'UTC');
insert into public.family_memberships (family_id, user_id, role, status) values
  ('f6200000-0000-0000-0000-000000000001', 'f6100000-0000-0000-0000-000000000001', 'owner', 'active');

insert into public.devices (
  id, family_id, user_id, nickname, model, public_key_pem, key_fingerprint,
  enrollment_state, policy_state, last_policy_revision, install_id)
values
  ('f6300000-0000-0000-0000-000000000001', 'f6200000-0000-0000-0000-000000000001',
   'f6100000-0000-0000-0000-000000000002', 'Live phone', 'Model W86',
   'live-key-w86', 'live-fingerprint-w86', 'active', 'active', 4, 'install-w86-live'),
  ('f6300000-0000-0000-0000-000000000002', 'f6200000-0000-0000-0000-000000000001',
   'f6100000-0000-0000-0000-000000000004', 'Revoked phone', 'Model W86',
   'revoked-key-w86', 'revoked-fingerprint-w86', 'revoked', 'none', 0, 'install-w86-revoked'),
  ('f6300000-0000-0000-0000-000000000003', 'f6200000-0000-0000-0000-000000000002',
   'f6100000-0000-0000-0000-000000000005', 'Other family phone', 'Model W86B',
   'other-key-w86', 'other-fingerprint-w86', 'active', 'active', 9, 'install-w86-other');

select extensions.plan(19);

-- ---------------------------------------------------------------------------
-- Privileges: authenticated only, never public/anon/service_role
-- ---------------------------------------------------------------------------
select extensions.ok(
  has_function_privilege('authenticated',
    'public.rpc_verify_device_identity_v1(text,uuid,uuid)', 'execute'),
  'a signed-in caller may ask about its own remembered device');
select extensions.ok(
  not has_function_privilege('anon',
    'public.rpc_verify_device_identity_v1(text,uuid,uuid)', 'execute'),
  'anon cannot call it: an identity question needs an identity');
select extensions.ok(
  not has_function_privilege('service_role',
    'public.rpc_verify_device_identity_v1(text,uuid,uuid)', 'execute'),
  'service_role has no execute grant either');

-- ---------------------------------------------------------------------------
-- A live device, asked by its own (possibly fresh) session
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims =
  '{"sub":"f6100000-0000-0000-0000-000000000002","role":"authenticated","is_anonymous":true}';

select extensions.is(
  public.rpc_verify_device_identity_v1(
    'install-w86-live', 'f6300000-0000-0000-0000-000000000001',
    'f6200000-0000-0000-0000-000000000001') ->> 'state',
  'active', 'a live device is reported active');
select extensions.is(
  public.rpc_verify_device_identity_v1(
    'install-w86-live', 'f6300000-0000-0000-0000-000000000001',
    'f6200000-0000-0000-0000-000000000001') ->> 'bound_to_caller',
  'true', 'and says the session is already bound to it');
select extensions.is(
  public.rpc_verify_device_identity_v1(
    'install-w86-live', 'f6300000-0000-0000-0000-000000000001',
    'f6200000-0000-0000-0000-000000000001') ->> 'device_id',
  'f6300000-0000-0000-0000-000000000001', 'it echoes the device the caller already remembered');
select extensions.is(
  public.rpc_verify_device_identity_v1(
    'install-w86-live', 'f6300000-0000-0000-0000-000000000001',
    'f6200000-0000-0000-0000-000000000001') ->> 'policy_revision',
  '4', 'and the policy revision the row holds');

-- A fresh anonymous account (the normal re-pair case) is not bound to the row yet,
-- but the row is still recognised: the answer distinguishes the two facts.
set local request.jwt.claims =
  '{"sub":"f6100000-0000-0000-0000-000000000003","role":"authenticated","is_anonymous":true}';
select extensions.is(
  public.rpc_verify_device_identity_v1(
    'install-w86-live', 'f6300000-0000-0000-0000-000000000001') ->> 'state',
  'active', 'a fresh session still recognises the device by install_id and device_id');
select extensions.is(
  public.rpc_verify_device_identity_v1(
    'install-w86-live', 'f6300000-0000-0000-0000-000000000001') ->> 'bound_to_caller',
  'false', 'but reports that this session is not the one bound to it');

-- ---------------------------------------------------------------------------
-- Revoked / family mismatch: named, but not adopted
-- ---------------------------------------------------------------------------
select extensions.is(
  public.rpc_verify_device_identity_v1(
    'install-w86-revoked', 'f6300000-0000-0000-0000-000000000002') ->> 'state',
  'revoked', 'a revoked device is reported revoked, not unknown and not active');

select extensions.is(
  public.rpc_verify_device_identity_v1(
    'install-w86-live', 'f6300000-0000-0000-0000-000000000001',
    'f6200000-0000-0000-0000-000000000002') ->> 'state',
  'family_mismatch', 'a remembered family that does not match the row is called out');

-- ---------------------------------------------------------------------------
-- Wrong install_id / unknown device: no row is named
-- ---------------------------------------------------------------------------
select extensions.is(
  public.rpc_verify_device_identity_v1(
    'install-w86-wrong', 'f6300000-0000-0000-0000-000000000001') ->> 'state',
  'unknown', 'a wrong install_id gets no row');
select extensions.is(
  public.rpc_verify_device_identity_v1(
    'install-w86-live', 'f6300000-0000-0000-0000-000000000003') ->> 'state',
  'unknown', 'and another family''s device is not named through a guessed id either');
select extensions.ok(
  public.rpc_verify_device_identity_v1(
    'install-w86-live', 'f6300000-0000-0000-0000-000000000003') ? 'device_id' is not true,
  'an unknown answer carries no device_id');
select extensions.ok(
  not exists (select 1 from public.audit_log
               where action = 'VERIFY_DEVICE_IDENTITY_REJECTED'
                 and detail ->> 'reason' = 'family_mismatch'
                 and target_id = 'f6300000-0000-0000-0000-000000000003'),
  'an unattributable pair writes no audit entry');

-- ---------------------------------------------------------------------------
-- Read-only: no row changed, no session bound, no policy touched
-- ---------------------------------------------------------------------------
reset role;
select extensions.is(
  (select count(*)::int from public.devices
    where id = 'f6300000-0000-0000-0000-000000000001'
      and user_id = 'f6100000-0000-0000-0000-000000000002'
      and enrollment_state = 'active'
      and policy_state = 'active'
      and last_policy_revision = 4),
  1, 'the verified row is untouched: same owner, state, policy and revision');

-- No session: refused with the auth code, like every other device entry point.
set local role authenticated;
set local request.jwt.claims = '{"role":"authenticated"}';
select extensions.throws_ok(
  $$select public.rpc_verify_device_identity_v1('install-w86-live', 'f6300000-0000-0000-0000-000000000001')$$,
  'PT401', 'UNAUTHENTICATED',
  'a caller with no session is refused');

-- A short install id is a malformed request, not a lookup.
set local request.jwt.claims =
  '{"sub":"f6100000-0000-0000-0000-000000000002","role":"authenticated","is_anonymous":true}';
select extensions.throws_ok(
  $$select public.rpc_verify_device_identity_v1('short', 'f6300000-0000-0000-0000-000000000001')$$,
  'PT400', 'VALIDATION_FAILED',
  'an install id too short to be one is refused before any row is read');

-- ---------------------------------------------------------------------------
-- Table privileges: the row is readable only through the RPC, not the table
-- ---------------------------------------------------------------------------
select extensions.ok(
  not has_table_privilege('authenticated', 'public.device_recovery_authorizations', 'select'),
  'the answer comes from the RPC, not from a table the client can read');

rollback;
