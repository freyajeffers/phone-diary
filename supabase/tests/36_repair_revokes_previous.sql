-- 36 — a phone that moves household moves, and leaves nothing behind
-- pgTAP: run with `supabase test db`
--
-- Found on the device, not in a test: one phone, two families, both device rows active.
-- Adoption on re-enrolment was scoped to the enrolling family, so the same installation
-- pairing with a second household either hit the unique constraint on devices.user_id
-- (same account) or inserted a second row and left the first `active` (different
-- anonymous accounts) — and that leftover row kept a key this server would still accept
-- ingest from, while the old family's portal listed a phone they no longer had.
--
-- A phone belongs to one household at a time: the row moves, and history stays where the
-- events were recorded.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(10);

insert into auth.users (id) values
  ('c1c1c1c1-c1c1-c1c1-c1c1-c1c1c1c1c1c1'),  -- the phone
  ('c2c2c2c2-c2c2-c2c2-c2c2-c2c2c2c2c2c2');  -- a parent of both households

insert into public.users (id, display_name) values
  ('c1c1c1c1-c1c1-c1c1-c1c1-c1c1c1c1c1c1', 'Device'),
  ('c2c2c2c2-c2c2-c2c2-c2c2-c2c2c2c2c2c2', 'Parent');

insert into public.families (id, name, created_by) values
  ('f1f1f1f1-f1f1-f1f1-f1f1-f1f1f1f1f1f1', 'First Household',
   'c2c2c2c2-c2c2-c2c2-c2c2-c2c2c2c2c2c2'),
  ('f2f2f2f2-f2f2-f2f2-f2f2-f2f2f2f2f2f2', 'Second Household',
   'c2c2c2c2-c2c2-c2c2-c2c2-c2c2c2c2c2c2');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('f1f1f1f1-f1f1-f1f1-f1f1-f1f1f1f1f1f1', 'c2c2c2c2-c2c2-c2c2-c2c2-c2c2c2c2c2c2', 'owner', 'active'),
  ('f2f2f2f2-f2f2-f2f2-f2f2-f2f2f2f2f2f2', 'c2c2c2c2-c2c2-c2c2-c2c2-c2c2c2c2c2c2', 'owner', 'active');

-- Pairing codes: one for each household, plus a third for the repeat enrollment.
insert into public.enrollment_sessions (family_id, code_hash, created_by, expires_at) values
  ('f1f1f1f1-f1f1-f1f1-f1f1-f1f1f1f1f1f1',
   extensions.digest('FIRSTCODE', 'sha256'), 'c2c2c2c2-c2c2-c2c2-c2c2-c2c2c2c2c2c2', now() + interval '10 minutes'),
  ('f2f2f2f2-f2f2-f2f2-f2f2-f2f2f2f2f2f2',
   extensions.digest('SECONDCODE', 'sha256'), 'c2c2c2c2-c2c2-c2c2-c2c2-c2c2c2c2c2c2', now() + interval '10 minutes'),
  ('f2f2f2f2-f2f2-f2f2-f2f2-f2f2f2f2f2f2',
   extensions.digest('THIRDCODE', 'sha256'), 'c2c2c2c2-c2c2-c2c2-c2c2-c2c2c2c2c2c2', now() + interval '10 minutes');

-- The RPC validates that this is a real SubjectPublicKeyInfo; a stub string is rejected
-- with VALIDATION_FAILED before any of the assertions run.
create temporary table pem as select
  E'-----BEGIN PUBLIC KEY-----\nMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAtest\n-----END PUBLIC KEY-----'::text as body;

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).
grant select on pem to authenticated;

-- ---------------------------------------------------------------------------
-- the phone enrols into the first household
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"c1c1c1c1-c1c1-c1c1-c1c1-c1c1c1c1c1c1","role":"authenticated"}';

select extensions.is(
  (public.rpc_enroll_device_v1('FIRSTCODE', 'Maya phone', (select body from pem), 'fp-install-xyz-0001', 'install-xyz-1')) ->> 'family_name',
  'First Household',
  'the phone enrols into the first household');

reset role;
select extensions.is(
  (select count(*)::int from public.devices where install_id = 'install-xyz-1'),
  1,
  'one row exists for the installation');

-- ---------------------------------------------------------------------------
-- the same installation pairs with a second household
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"c1c1c1c1-c1c1-c1c1-c1c1-c1c1c1c1c1c1","role":"authenticated"}';

select extensions.is(
  (public.rpc_enroll_device_v1('SECONDCODE', 'Maya phone', (select body from pem), 'fp-install-xyz-0001', 'install-xyz-1')) ->> 'family_name',
  'Second Household',
  'the same installation can enrol into a second household');

reset role;
update public.devices
   set policy_state = 'active'
 where install_id = 'install-xyz-1';

set local role authenticated;
set local request.jwt.claims = '{"sub":"c1c1c1c1-c1c1-c1c1-c1c1-c1c1c1c1c1c1","role":"authenticated"}';

select extensions.is(
  (public.rpc_enroll_device_v1('THIRDCODE', 'Maya phone', (select body from pem), 'fp-install-xyz-0001', 'install-xyz-1')) ->> 'reused',
  'true',
  'enrolling again adopts rather than inserts');

reset role;
select extensions.is(
  (select count(*)::int from public.devices where install_id = 'install-xyz-1'),
  1,
  'still exactly one row — a phone is one device, not one per household');

select extensions.is(
  (select family_id from public.devices where install_id = 'install-xyz-1'),
  'f2f2f2f2-f2f2-f2f2-f2f2-f2f2f2f2f2f2'::uuid,
  'and it now belongs to the household it last paired with');

select extensions.is(
  (select count(*)::int from public.devices
    where install_id = 'install-xyz-1' and family_id = 'f1f1f1f1-f1f1-f1f1-f1f1-f1f1f1f1f1f1'),
  0,
  'the first household is left with no device claiming to be that phone');

select extensions.is(
  (select enrollment_state from public.devices where install_id = 'install-xyz-1'),
  'active',
  'the moved row is active, not revoked: it is the same phone, still working');

select extensions.is(
  (select policy_state from public.devices where install_id = 'install-xyz-1'),
  'active',
  'same-family recovery keeps the existing active policy');

select extensions.is(
  (select count(*)::int from public.devices
    where enrollment_state = 'active' and install_id = 'install-xyz-1'),
  1,
  'and exactly one household holds it');

select * from extensions.finish();
rollback;
