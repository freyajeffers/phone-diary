-- 08 — push endpoints: UnifiedPush registration, validation, privacy
-- pgTAP: run with `npx supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(11);

-- ---------------------------------------------------------------------------
-- fixtures: one family, a parent, and two devices
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('33333333-3333-3333-3333-333333333333'),
  ('44444444-4444-4444-4444-444444444444');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent'),
  ('33333333-3333-3333-3333-333333333333', 'Device A user'),
  ('44444444-4444-4444-4444-444444444444', 'Device B user');

insert into public.families (id, name, created_by)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Family A', '11111111-1111-1111-1111-111111111111');

insert into public.family_memberships (family_id, user_id, role, status)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state) values
  ('dddddddd-dddd-dddd-dddd-dddddddddddd', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
   '33333333-3333-3333-3333-333333333333', 'Device A', 'key-a', 'fp-a', 'active'),
  ('eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
   '44444444-4444-4444-4444-444444444444', 'Device B', 'key-b', 'fp-b', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- as device A
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';

select extensions.is(
  public.rpc_register_push_v1(
    'ntfy',
    'https://ntfy.sh/up_v2_abcdefghijklmnop',
    'tk_secret_token_value',
    null, null) ->> 'ok',
  'true',
  'a device registers a plain UnifiedPush endpoint');

select extensions.throws_ok(
  $$select public.rpc_register_push_v1('ntfy', 'http://ntfy.sh/topic', null, null, null)$$,
  'PT400',
  null,
  'a non-https endpoint is refused');

select extensions.throws_ok(
  $$select public.rpc_register_push_v1(
      'ntfy', 'https://ntfy.sh/topic', null,
      'BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4',
      null)$$,
  'PT400',
  null,
  'a webpush key without its auth secret is refused');

select extensions.is(
  public.rpc_register_push_v1(
    'nextpush',
    'https://push.example.org/up/device-a',
    null,
    'BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4',
    'BTBZMqHH6r4Tts7J_aSIgg') ->> 'encrypted',
  'true',
  're-registering replaces the endpoint instead of adding a second one');

select extensions.is(
  (select count(*)::int from public.push_endpoints where device_id = 'dddddddd-dddd-dddd-dddd-dddddddddddd'),
  1,
  'one device holds exactly one endpoint');

select extensions.is(
  (select endpoint from public.push_endpoints where device_id = 'dddddddd-dddd-dddd-dddd-dddddddddddd'),
  'https://push.example.org/up/device-a',
  're-registration keeps a single row and replaces the endpoint in place');

-- ---------------------------------------------------------------------------
-- privacy: the endpoint is a bearer credential
-- ---------------------------------------------------------------------------
select extensions.is(
  (select count(*)::int from public.push_endpoints),
  1,
  'device A sees its own endpoint');

set local request.jwt.claims = '{"sub":"44444444-4444-4444-4444-444444444444","role":"authenticated","is_anonymous":true}';

select extensions.is(
  (select count(*)::int from public.push_endpoints where device_id = 'dddddddd-dddd-dddd-dddd-dddddddddddd'),
  0,
  'device B cannot read device A''s endpoint');

set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  (select count(*)::int from public.push_endpoints),
  0,
  'not even the parent can read a device''s push endpoint');

select extensions.throws_ok(
  $$select public.rpc_register_push_v1('ntfy', 'https://ntfy.sh/x', null, null, null)$$,
  'PT403',
  null,
  'a parent account is not a device and cannot register an endpoint');

-- ---------------------------------------------------------------------------
-- unregister
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';

select extensions.is(
  public.rpc_unregister_push_v1() ->> 'removed',
  '1',
  'unregistering removes the endpoint');

select * from extensions.finish();

rollback;
