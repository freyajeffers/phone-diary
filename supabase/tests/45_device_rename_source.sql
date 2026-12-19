-- 45 — who named the phone
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(5);

insert into auth.users (id) values
  ('55555555-5555-5555-5555-555555555555'),
  ('66666666-6666-6666-6666-666666666666'),
  ('77777777-7777-7777-7777-777777777777');

insert into public.users (id, display_name) values
  ('55555555-5555-5555-5555-555555555555', 'Parent'),
  ('66666666-6666-6666-6666-666666666666', 'Child phone'),
  ('77777777-7777-7777-7777-777777777777', 'Stranger');

insert into public.families (id, name, created_by) values
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', 'Naming Family',
   '55555555-5555-5555-5555-555555555555');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', '55555555-5555-5555-5555-555555555555',
   'owner', 'active');

insert into public.devices
  (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-0000-0000-0000-000000000045', 'cccccccc-cccc-cccc-cccc-cccccccccccc',
        '66666666-6666-6666-6666-666666666666', 'Pixel 7a', 'k', 'fp-name', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).
set local role authenticated;

-- the phone renames itself
set local request.jwt.claims = '{"sub":"66666666-6666-6666-6666-666666666666","role":"authenticated"}';

select extensions.is(
  (public.rpc_rename_device_v1('dddddddd-0000-0000-0000-000000000045', 'Maddie''s phone')) ->> 'set_by',
  'child',
  'a rename from the phone is recorded as the child''s');

reset role;
select extensions.is(
  (select nickname_set_by from public.devices where id = 'dddddddd-0000-0000-0000-000000000045'),
  'child',
  'and the column says so, which is what the portal reads');

-- a parent renames it
set local role authenticated;
set local request.jwt.claims = '{"sub":"55555555-5555-5555-5555-555555555555","role":"authenticated"}';

select extensions.is(
  (public.rpc_rename_device_v1('dddddddd-0000-0000-0000-000000000045', 'Daughter''s phone')) ->> 'set_by',
  'parent',
  'a rename by a parent replaces the mark');

-- a stranger cannot
set local request.jwt.claims = '{"sub":"77777777-7777-7777-7777-777777777777","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_rename_device_v1('dddddddd-0000-0000-0000-000000000045', 'Mine now')$$,
  'PT403', 'FORBIDDEN',
  'someone outside the family is refused');

reset role;
select extensions.is(
  (select nickname || '/' || nickname_set_by from public.devices
    where id = 'dddddddd-0000-0000-0000-000000000045'),
  'Daughter''s phone/parent',
  'the refused rename changed nothing');

select * from extensions.finish();
rollback;
