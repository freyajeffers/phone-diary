-- 29 — restore codes: parent-issued, single-use, short-lived
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(8);

insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('22222222-2222-2222-2222-222222222222'),
  ('33333333-3333-3333-3333-333333333333'),
  ('44444444-4444-4444-4444-444444444444');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent'),
  ('22222222-2222-2222-2222-222222222222', 'Other parent'),
  ('33333333-3333-3333-3333-333333333333', 'Device user'),
  ('44444444-4444-4444-4444-444444444444', 'Someone else');

insert into public.families (id, name, created_by) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Restore Family', '11111111-1111-1111-1111-111111111111'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'Other Family', '22222222-2222-2222-2222-222222222222');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active'),
  ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', '22222222-2222-2222-2222-222222222222', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-0000-0000-0000-000000000111', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Restore Device', 'k', 'fp-restore', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

-- ---------------------------------------------------------------------------
-- the parent issues one
-- ---------------------------------------------------------------------------
create temp table issued as
  select public.rpc_create_restore_code_v1(
    'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
    'dddddddd-0000-0000-0000-000000000111', 15) as payload;

select extensions.is(
  length((select payload ->> 'code' from issued)),
  10,
  'a parent gets a ten-character code to read to the phone');

select extensions.is(
  (select count(*) from public.restore_authorizations
   where family_id = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa'),
  1::bigint,
  'one authorisation is recorded');

reset role;

select extensions.is(
  (select count(*) from public.restore_authorizations r
   where r.code_hash = (select payload ->> 'code' from issued)),
  0::bigint,
  'the code itself is never stored, only its hash');

set local role authenticated;

set local request.jwt.claims = '{"sub":"22222222-2222-2222-2222-222222222222","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_create_restore_code_v1('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-000000000111',15)$$,
  'PT404',
  null,
  'a parent from another family cannot issue a code for this device');

-- ---------------------------------------------------------------------------
-- the phone spends it, once
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"44444444-4444-4444-4444-444444444444","role":"authenticated"}';

select extensions.is(
  (public.rpc_consume_restore_code_v1((select payload ->> 'code' from issued))) ->> 'device_id',
  'dddddddd-0000-0000-0000-000000000111',
  'a fresh install can spend the code and learns which device it is for');

select extensions.throws_ok(
  format($$select public.rpc_consume_restore_code_v1(%L)$$, (select payload ->> 'code' from issued)),
  'PT404',
  null,
  'the same code cannot be spent twice');

-- ---------------------------------------------------------------------------
-- an expired code is worthless
-- ---------------------------------------------------------------------------
reset role;

insert into public.restore_authorizations
  (family_id, device_id, code_hash, created_by, expires_at)
values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'dddddddd-0000-0000-0000-000000000111',
   encode(sha256('EXPIREDCODE'::bytea), 'hex'), '11111111-1111-1111-1111-111111111111',
   now() - interval '1 minute');

set local role authenticated;
set local request.jwt.claims = '{"sub":"44444444-4444-4444-4444-444444444444","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_consume_restore_code_v1('EXPIREDCODE')$$,
  'PT404',
  null,
  'an expired code is refused like a wrong one');

-- Reading the table directly needs the owner: RLS hides it from the anonymous
-- device that just tried to spend the code.
reset role;

select extensions.is(
  (select count(*) from public.restore_authorizations r
   where r.code_hash = encode(sha256('EXPIREDCODE'::bytea), 'hex')
     and consumed_at is null and expires_at < now()),
  1::bigint,
  'expiry does not consume the row, so a parent can see it lapsed');

select * from extensions.finish();

rollback;
