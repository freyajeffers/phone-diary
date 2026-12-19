-- 35 — a pairing code survives being typed the way the screen suggests
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(5);

-- ---------------------------------------------------------------------------
-- fixtures: a family and one unused code, stored the way the RPC creates it
-- ---------------------------------------------------------------------------
insert into auth.users (id) values ('66666666-6666-6666-6666-666666666666');
insert into public.users (id, display_name) values
  ('66666666-6666-6666-6666-666666666666', 'Parent');

insert into public.families (id, name, created_by) values
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', 'Typing House', '66666666-6666-6666-6666-666666666666');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', '66666666-6666-6666-6666-666666666666', 'owner', 'active');

-- The code the parent reads is ABCD-EFGH; the hash is of the bare characters.
insert into public.enrollment_sessions (family_id, code_hash, created_by, expires_at)
values ('cccccccc-cccc-cccc-cccc-cccccccccccc',
        extensions.digest('ABCDEFGH', 'sha256'),
        '66666666-6666-6666-6666-666666666666',
        now() + interval '15 minutes');

insert into public.enrollment_sessions (family_id, code_hash, created_by, expires_at)
values ('cccccccc-cccc-cccc-cccc-cccccccccccc',
        extensions.digest('ZZZZZZZZ', 'sha256'),
        '66666666-6666-6666-6666-666666666666',
        now() + interval '15 minutes');

-- A PEM that passes the shape check the RPC applies; the key is not verified here.
create temporary table pem as select
  E'-----BEGIN PUBLIC KEY-----\nMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAtest\n-----END PUBLIC KEY-----'::text as body;
grant select on pem to authenticated;

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- the same secret, however it was typed
-- ---------------------------------------------------------------------------
select extensions.is(
  public.normalise_pairing_code('abcd-efgh'),
  'ABCDEFGH',
  'dashes and lower case are cosmetic');

select extensions.is(
  public.normalise_pairing_code('  ABCD EFGH  '),
  'ABCDEFGH',
  'spaces are cosmetic too');

set local role authenticated;
set local request.jwt.claims = '{"sub":"66666666-6666-6666-6666-666666666666","role":"authenticated"}';

-- Typed exactly as the app's hint shows it, by someone who does not strip punctuation.
select extensions.is(
  (public.rpc_enroll_device_v1(
     'abcd-efgh', 'Kitchen phone',
     (select body from pem), 'fp-typing-000001',
     'install-typing-0001')) ->> 'family_name',
  'Typing House',
  'a dashed, lower-case code enrolls');

reset role;
select extensions.is(
  (select count(*)::int from public.devices
    where family_id = 'cccccccc-cccc-cccc-cccc-cccccccccccc'),
  1,
  'and it created exactly one device');

set local role authenticated;
set local request.jwt.claims = '{"sub":"66666666-6666-6666-6666-666666666666","role":"authenticated"}';

-- The normalisation must not become a wildcard: an unknown code is still unknown.
select extensions.throws_ok(
  $$select public.rpc_enroll_device_v1('qqqq-qqqq', 'Nope',
      (select body from pem), 'fp-typing-000002',
      'install-typing-0002')$$,
  'PT404', 'NOT_FOUND',
  'a code that matches nothing is still not found');

select * from extensions.finish();
rollback;
