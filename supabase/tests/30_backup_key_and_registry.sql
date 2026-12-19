-- 30 — backup keys and provenance: a restore only accepts this device's own file
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(8);

insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('33333333-3333-3333-3333-333333333333'),
  ('44444444-4444-4444-4444-444444444444');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent'),
  ('33333333-3333-3333-3333-333333333333', 'Device user'),
  ('44444444-4444-4444-4444-444444444444', 'Fresh install');

insert into public.families (id, name, created_by)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Backup Family', '11111111-1111-1111-1111-111111111111');

insert into public.family_memberships (family_id, user_id, role, status)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-0000-0000-0000-000000000121', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Backup Device', 'k', 'fp-backup', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- The device asks for its key. It is created on first call and stable afterwards.
set local role authenticated;
set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';

create temp table first_key as
  select public.rpc_backup_key_v1() as payload;

create temp table second_key as
  select public.rpc_backup_key_v1() as payload;

select extensions.throws_ok(
  $$select public.rpc_register_backup_v1('not-a-hash', 10)$$,
  'PT422',
  null,
  'a malformed hash is refused rather than registered');

select extensions.is(
  (public.rpc_register_backup_v1(repeat('a', 64), 4096)) ->> 'registered',
  'true',
  'a device can register the backup it just wrote');

-- A parent issues a restore code for this device.
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';
create temp table code as
  select public.rpc_create_restore_code_v1(
    'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
    'dddddddd-0000-0000-0000-000000000121', 15) as payload;

-- The fresh install tries to restore a file this device never wrote.
set local request.jwt.claims = '{"sub":"44444444-4444-4444-4444-444444444444","role":"authenticated"}';

select extensions.throws_ok(
  format($$select public.rpc_consume_restore_code_v1(%L, %L)$$,
         (select payload ->> 'code' from code), repeat('f', 64)),
  'PT404',
  null,
  'a file this device did not write is refused');

-- A refused file must not consume the code: a parent who issued one has to be able
-- to try again with the real file, and an attacker gains nothing from probing because
-- a match requires the exact registered hash.
select extensions.is(
  (public.rpc_consume_restore_code_v1(
     (select payload ->> 'code' from code), repeat('a', 64))) ->> 'backup_verified',
  'true',
  'a refused file leaves the code usable for the real backup');

-- A second code, this time with the file the device registered.
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';
create temp table code2 as
  select public.rpc_create_restore_code_v1(
    'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
    'dddddddd-0000-0000-0000-000000000121', 15) as payload;

set local request.jwt.claims = '{"sub":"44444444-4444-4444-4444-444444444444","role":"authenticated"}';

select extensions.is(
  (public.rpc_consume_restore_code_v1(
     (select payload ->> 'code' from code2), repeat('a', 64))) ->> 'backup_verified',
  'true',
  'the registered file is verified and the restore proceeds');

select extensions.throws_ok(
  format($$select public.rpc_consume_restore_code_v1(%L, %L)$$,
         (select payload ->> 'code' from code2), repeat('a', 64)),
  'PT404',
  null,
  'the key is released once: a spent code cannot be replayed');

-- The key the device received is the one stored for it.
reset role;

select extensions.is(
  (select count(*) from public.backup_keys
   where device_id = 'dddddddd-0000-0000-0000-000000000121'),
  1::bigint,
  'one key per device, created on first use');

select extensions.is(
  ((select payload ->> 'key' from first_key)),
  ((select key_material from public.backup_keys
    where device_id = 'dddddddd-0000-0000-0000-000000000121')),
  'the key handed to the device is the key the server keeps for a later restore');

select * from extensions.finish();

rollback;
