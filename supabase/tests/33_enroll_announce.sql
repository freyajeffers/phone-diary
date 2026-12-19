-- 33 — enrollment announces itself, and re-enrolling cannot duplicate a phone
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(13);

-- ---------------------------------------------------------------------------
-- fixtures: a family with an owner, and pairing codes we can spend
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('66666666-6666-6666-6666-666666666666'),  -- installation A, first tap
  ('77777777-7777-7777-7777-777777777777'),  -- installation A, second tap
  ('88888888-8888-8888-8888-888888888888'),  -- a stranger
  ('99999999-9999-9999-9999-999999999999'),  -- the parent
  ('abababab-abab-abab-abab-abababababab');  -- installation B, for the response check

insert into public.users (id, display_name) values
  ('66666666-6666-6666-6666-666666666666', 'Device A'),
  ('77777777-7777-7777-7777-777777777777', 'Device A again'),
  ('88888888-8888-8888-8888-888888888888', 'Stranger'),
  ('99999999-9999-9999-9999-999999999999', 'Parent'),
  ('abababab-abab-abab-abab-abababababab', 'Device B');

insert into public.families (id, name, created_by) values
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', 'Winslow House',
   '99999999-9999-9999-9999-999999999999');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', '99999999-9999-9999-9999-999999999999',
   'owner', 'active');

-- Codes are stored as sha256(upper(code)), exactly as rpc_create_pairing_code_v1 writes
-- them, so the test spends the same kind of row the portal issues.
insert into public.enrollment_sessions (family_id, code_hash, created_by, expires_at) values
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', extensions.digest('FIRSTTAP', 'sha256'),
   '99999999-9999-9999-9999-999999999999', now() + interval '15 minutes'),
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', extensions.digest('SECONDTAP', 'sha256'),
   '99999999-9999-9999-9999-999999999999', now() + interval '15 minutes'),
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', extensions.digest('OLDCLIENT', 'sha256'),
   '99999999-9999-9999-9999-999999999999', now() + interval '15 minutes'),
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', extensions.digest('SPENTCODE', 'sha256'),
   '99999999-9999-9999-9999-999999999999', now() + interval '15 minutes'),
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', extensions.digest('NAMEDCD1', 'sha256'),
   '99999999-9999-9999-9999-999999999999', now() + interval '15 minutes');

update public.enrollment_sessions
   set consumed_at = now()
 where code_hash = extensions.digest('SPENTCODE', 'sha256');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- A PEM that satisfies the shape check without being a real key.
create temporary table pem as select
  E'-----BEGIN PUBLIC KEY-----\nMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAtest\n-----END PUBLIC KEY-----'::text as body;

-- The assertions run as `authenticated`; a temp table owned by postgres is invisible
-- to that role until it is granted (the error names the pg_temp schema).
grant select on pem to authenticated;

-- ---------------------------------------------------------------------------
-- first tap: a device row, and the family it joined named in the response
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"66666666-6666-6666-6666-666666666666","role":"authenticated"}';

select extensions.is(
  (public.rpc_enroll_device_v1('FIRSTTAP', 'Pixel 7a', (select body from pem), 'fp-first-tap-0001', 'install-a-0001')) ->> 'reused',
  'false',
  'a first enrollment creates the device');

reset role;
select extensions.is(
  (select count(*)::int from public.devices where install_id = 'install-a-0001'),
  1,
  'one device row exists for the installation');

-- Kept as the owner: a stranger cannot select another family's device row, which is
-- exactly why the rename assertions below need the id handed to them.
create temporary table dev_ids as
  select id from public.devices where install_id = 'install-a-0001';
grant select on dev_ids to authenticated;

select extensions.is(
  (select d.nickname from public.devices d where d.install_id = 'install-a-0001'),
  'Pixel 7a',
  'the phone names itself at enrollment, rather than "Android phone"');

-- ---------------------------------------------------------------------------
-- second tap, same installation, different anonymous user: the row is adopted
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"77777777-7777-7777-7777-777777777777","role":"authenticated"}';

select extensions.is(
  (public.rpc_enroll_device_v1('SECONDTAP', 'Pixel 7a', (select body from pem), 'fp-second-tap-0002', 'install-a-0001')) ->> 'reused',
  'true',
  're-enrolling the same installation reports reuse');

reset role;
select extensions.is(
  (select count(*)::int from public.devices
    where family_id = 'cccccccc-cccc-cccc-cccc-cccccccccccc' and install_id = 'install-a-0001'),
  1,
  'the second tap did not create a second phone');

select extensions.is(
  (select d.user_id = '77777777-7777-7777-7777-777777777777' from public.devices d
    where d.install_id = 'install-a-0001'),
  true,
  'the adopted row now belongs to the account that paired it');

-- ---------------------------------------------------------------------------
-- an older client that sends no install id still works
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"88888888-8888-8888-8888-888888888888","role":"authenticated"}';

select extensions.is(
  (public.rpc_enroll_device_v1('OLDCLIENT', 'Old build', (select body from pem), 'fp-old-client-0003')) ->> 'reused',
  'false',
  'a client with no install id still enrolls');

-- ---------------------------------------------------------------------------
-- renaming: the pairing account may name its phone, a stranger may not
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"77777777-7777-7777-7777-777777777777","role":"authenticated"}';

select extensions.is(
  (public.rpc_rename_device_v1((select id from dev_ids), 'Maya''s phone')) ->> 'nickname',
  'Maya''s phone',
  'the phone can rename itself after pairing');

select extensions.throws_ok(
  $$select public.rpc_rename_device_v1((select id from dev_ids), '   ')$$,
  'PT400', 'VALIDATION_FAILED',
  'a blank nickname is refused');

set local request.jwt.claims = '{"sub":"88888888-8888-8888-8888-888888888888","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_rename_device_v1((select id from dev_ids), 'Not mine')$$,
  'PT403', 'FORBIDDEN',
  'a stranger cannot rename another family''s phone');

-- ---------------------------------------------------------------------------
-- failure modes the app must turn into sentences
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$select public.rpc_enroll_device_v1('NOSUCHCD', 'Pixel', '-----BEGIN PUBLIC KEY-----xxxxxxxxxxxxxxxxxxxxxxxx', 'fp-unknown-code-0004', 'install-b-0002')$$,
  'PT404', 'NOT_FOUND',
  'an unknown pairing code is not found');

select extensions.throws_ok(
  $$select public.rpc_enroll_device_v1('SPENTCODE', 'Pixel', '-----BEGIN PUBLIC KEY-----xxxxxxxxxxxxxxxxxxxxxxxx', 'fp-spent-code-0005', 'install-b-0002')$$,
  'PT410', 'EXPIRED',
  'a spent code says expired, not not-found');

-- The response names the family so the phone can confirm what it joined instead of
-- showing an unchanged screen. Asserted on a live code, because a spent one throws.
set local request.jwt.claims = '{"sub":"abababab-abab-abab-abab-abababababab","role":"authenticated"}';

select extensions.is(
  (public.rpc_enroll_device_v1('NAMEDCD1', 'Kitchen tablet', (select body from pem), 'fp-kitchen-tablet-0006', 'install-b-0007')) ->> 'family_name',
  'Winslow House',
  'the enrollment response says which family the phone joined');

select * from extensions.finish();
rollback;
