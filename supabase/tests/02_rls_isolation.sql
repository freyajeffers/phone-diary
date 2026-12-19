-- 02 — cross-family isolation (§13.3, §17.10)
-- pgTAP: run with `npx supabase test db`
--
-- Fixtures are created as the owner, then the session switches to
-- `authenticated` with a JWT claim so the policies see a real caller.
begin;

create extension if not exists pgtap with schema extensions;

select extensions.plan(6);

insert into auth.users (id, email) values
  ('11111111-1111-1111-1111-111111111111', 'a@example.test'),
  ('22222222-2222-2222-2222-222222222222', 'b@example.test');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent A'),
  ('22222222-2222-2222-2222-222222222222', 'Parent B');

insert into public.families (id, name, created_by) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Family A', '11111111-1111-1111-1111-111111111111'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'Family B', '22222222-2222-2222-2222-222222222222');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', '22222222-2222-2222-2222-222222222222', 'owner', 'active');

insert into public.devices (id, family_id, nickname, public_key_pem, key_fingerprint) values
  ('dddddddd-dddd-dddd-dddd-dddddddddddd', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
   'Device A', 'key-a', 'fp-a'),
  ('eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee', 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb',
   'Device B', 'key-b', 'fp-b');

-- let the caller reach pgTAP itself (rolled back with the transaction)
grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  (select count(*)::int from public.families),
  1,
  'member sees exactly one family');

select extensions.is(
  (select count(*)::int from public.families where id = 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb'),
  0,
  'family B is invisible');

select extensions.is(
  (select count(*)::int from public.devices),
  1,
  'member sees exactly one device');

select extensions.is(
  (select count(*)::int from public.devices where id = 'eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee'),
  0,
  'device B is invisible');

select extensions.throws_ok(
  $$insert into public.devices (family_id, nickname, public_key_pem, key_fingerprint)
    values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'intruder', 'k', 'f')$$,
  '42501',
  null,
  'client write is denied by the grant floor');

select extensions.is(
  public.ensure_user('Parent A'),
  '11111111-1111-1111-1111-111111111111'::uuid,
  'ensure_user returns the caller and is idempotent');

select * from extensions.finish();

rollback;
