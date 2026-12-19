-- 07 — onboarding: family creation, invites, device pairing
-- pgTAP: run with `npx supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(16);

-- ---------------------------------------------------------------------------
-- fixtures
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('22222222-2222-2222-2222-222222222222'),
  ('33333333-3333-3333-3333-333333333333'),
  ('44444444-4444-4444-4444-444444444444'),
  ('55555555-5555-5555-5555-555555555555');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Owner'),
  ('22222222-2222-2222-2222-222222222222', 'Co-parent'),
  ('33333333-3333-3333-3333-333333333333', 'Device'),
  ('44444444-4444-4444-4444-444444444444', 'Viewer'),
  ('55555555-5555-5555-5555-555555555555', 'Stranger');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- family creation, as the first user
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  public.rpc_create_family_v1('  Jeffers Household  ') ->> 'role',
  'owner',
  'creating a family makes the caller its owner');

select extensions.throws_ok(
  $$select public.rpc_create_family_v1('   ')$$,
  'PT400',
  null,
  'a blank family name is refused');

reset role;

select extensions.is(
  (select role from public.family_memberships
    where user_id = '11111111-1111-1111-1111-111111111111'),
  'owner',
  'the owner membership is active, not merely invited');

-- a viewer and a non-member for the authorization tests below
insert into public.family_memberships (family_id, user_id, role, status)
select id, '44444444-4444-4444-4444-444444444444', 'viewer', 'active'
from public.families where created_by = '11111111-1111-1111-1111-111111111111';

-- known-token invites so the accept path is deterministic
insert into public.family_invites (family_id, role, token_hash, expires_at, created_by)
select id, 'parent', extensions.digest('known-invite-token-1234567890', 'sha256'),
       now() + interval '1 day', '11111111-1111-1111-1111-111111111111'
from public.families where created_by = '11111111-1111-1111-1111-111111111111';

insert into public.family_invites (family_id, role, token_hash, expires_at, created_by)
select id, 'parent', extensions.digest('expired-invite-token-123456789', 'sha256'),
       now() - interval '1 minute', '11111111-1111-1111-1111-111111111111'
from public.families where created_by = '11111111-1111-1111-1111-111111111111';

-- ---------------------------------------------------------------------------
-- invite creation and authorization
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.matches(
  public.rpc_create_invite_v1(
    (select id from public.families where created_by = '11111111-1111-1111-1111-111111111111'),
    'parent') ->> 'token',
  '^[A-Za-z0-9_-]{43}$',
  'the invite token is 32 bytes of url-safe base64');

set local request.jwt.claims = '{"sub":"55555555-5555-5555-5555-555555555555","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_create_invite_v1(
      (select id from public.families where created_by = '11111111-1111-1111-1111-111111111111'),
      'parent')$$,
  'PT404',
  null,
  'a non-member cannot create an invite');

set local request.jwt.claims = '{"sub":"44444444-4444-4444-4444-444444444444","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_create_invite_v1(
      (select id from public.families where created_by = '11111111-1111-1111-1111-111111111111'),
      'parent')$$,
  'PT403',
  null,
  'a viewer cannot create an invite');

-- ---------------------------------------------------------------------------
-- accepting invites
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"22222222-2222-2222-2222-222222222222","role":"authenticated"}';

select extensions.is(
  public.rpc_accept_invite_v1('known-invite-token-1234567890') ->> 'role',
  'parent',
  'a co-parent accepts the invite and joins as parent');

select extensions.throws_ok(
  $$select public.rpc_accept_invite_v1('known-invite-token-1234567890')$$,
  'PT409',
  null,
  'a used invite cannot be reused');

set local request.jwt.claims = '{"sub":"55555555-5555-5555-5555-555555555555","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_accept_invite_v1('expired-invite-token-123456789')$$,
  'PT410',
  null,
  'an expired invite is refused');

-- ---------------------------------------------------------------------------
-- pairing codes and device enrollment
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.matches(
  public.rpc_create_pairing_code_v1(
    (select id from public.families where created_by = '11111111-1111-1111-1111-111111111111')
  ) ->> 'code',
  '^[A-HJ-NP-Z2-9]{8}$',
  'the pairing code is 8 characters with no ambiguous glyphs');

reset role;

-- deterministic codes for the enrollment path
insert into public.enrollment_sessions (family_id, code_hash, created_by, expires_at)
select id, extensions.digest('TESTCODE', 'sha256'),
       '11111111-1111-1111-1111-111111111111', now() + interval '15 minutes'
from public.families where created_by = '11111111-1111-1111-1111-111111111111';

insert into public.enrollment_sessions (family_id, code_hash, created_by, expires_at)
select id, extensions.digest('SECONDCD', 'sha256'),
       '11111111-1111-1111-1111-111111111111', now() + interval '15 minutes'
from public.families where created_by = '11111111-1111-1111-1111-111111111111';

set local role authenticated;
set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';

select extensions.is(
  public.rpc_enroll_device_v1(
    'testcode',
    'Child phone',
    '-----BEGIN PUBLIC KEY-----MIIBtestkeymaterialplaceholder-----END PUBLIC KEY-----',
    'aa:bb:cc:dd:ee:ff:00:11') #>> '{enrollment_state}',
  'active',
  'a device enrolls with a lowercase-typed pairing code');

-- read the result as the owner: the device user cannot see the families row it
-- belongs to, so comparing from inside that session would be NULL vs NULL
reset role;

select extensions.is(
  (select d.family_id from public.devices d
    where d.user_id = '33333333-3333-3333-3333-333333333333')
  = (select id from public.families where created_by = '11111111-1111-1111-1111-111111111111'),
  true,
  'the device lands in the family that issued the code');

set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_enroll_device_v1(
      'TESTCODE', 'Second attempt',
      '-----BEGIN PUBLIC KEY-----MIIBtestkeymaterialplaceholder-----END PUBLIC KEY-----',
      'aa:bb:cc:dd:ee:ff:00:11')$$,
  'PT410',
  null,
  'a consumed pairing code no longer resolves');

select extensions.throws_ok(
  $$select public.rpc_enroll_device_v1(
      'SECONDCD', 'Bad key', 'not-a-pem', 'aa:bb:cc:dd:ee:ff:00:11')$$,
  'PT400',
  null,
  'a placeholder public key is refused');

reset role;

select extensions.is(
  (select (public.verify_audit_chain(id)) ->> 'broken'
     from public.families where created_by = '11111111-1111-1111-1111-111111111111'),
  '0',
  'the onboarding actions leave an intact audit chain');

select extensions.is(
  (select (public.verify_audit_chain(id)) ->> 'entries'
     from public.families where created_by = '11111111-1111-1111-1111-111111111111')::int >= 5,
  true,
  'creation, invites, pairing, and enrollment are all audited');

select * from extensions.finish();

rollback;
