-- 32 — an entry point: creating a family, and joining one
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(13);

-- ---------------------------------------------------------------------------
-- fixtures
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('44444444-4444-4444-4444-444444444444'),
  ('55555555-5555-5555-5555-555555555555');

insert into public.users (id, display_name) values
  ('44444444-4444-4444-4444-444444444444', 'Stranger'),
  ('55555555-5555-5555-5555-555555555555', 'Invited parent');

-- A family that already exists, so the invite tests have somewhere to invite into.
insert into public.families (id, name, created_by, timezone) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Winslow House',
   '44444444-4444-4444-4444-444444444444', 'America/Los_Angeles');

-- The creator needs a membership row too: `create_by` on the family is not a role, and
-- the invite tests need a genuine owner. (The old seed created families without one,
-- which is part of why nothing could be done from the portal.)
insert into public.family_memberships (family_id, user_id, role, status) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '44444444-4444-4444-4444-444444444444',
   'owner', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"55555555-5555-5555-5555-555555555555","role":"authenticated"}';

-- ---------------------------------------------------------------------------
-- creating a family: a stranger with no membership can, exactly once
-- ---------------------------------------------------------------------------
-- 5555 owns nothing yet, so this call creates. (The aaaa family above has 4444 as its
-- creator but no membership row, which is exactly the state the old seed left behind.)
select extensions.is(
  (public.rpc_create_family_v1('  Jeffers Household  ')) ->> 'created',
  'true',
  'a first call creates a family');

select extensions.is(
  (public.rpc_create_family_v1('Jeffers Household, again')) ->> 'created',
  'false',
  'a second call — the double-tapped form — does not create another');

reset role;
select extensions.is(
  (select count(*)::int from public.families
    where created_by = '55555555-5555-5555-5555-555555555555'),
  1,
  'the caller owns exactly one family despite two calls');

select extensions.is(
  (select name from public.families
    where created_by = '55555555-5555-5555-5555-555555555555'),
  'Jeffers Household',
  'the name is trimmed, and the second call did not overwrite it');

select extensions.is(
  (select role from public.family_memberships
    where user_id = '55555555-5555-5555-5555-555555555555'),
  'owner',
  'the creator is an active owner');

-- ---------------------------------------------------------------------------
-- validation
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"55555555-5555-5555-5555-555555555555","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_create_family_v1('   ')$$,
  'PT400', 'VALIDATION_FAILED',
  'a blank name is refused, not turned into a nameless household');

select extensions.throws_ok(
  $$select public.rpc_create_family_v1(repeat('x', 81))$$,
  'PT400', 'VALIDATION_FAILED',
  'a name over 80 characters is refused');

-- ---------------------------------------------------------------------------
-- joining by invite: the second parent
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"44444444-4444-4444-4444-444444444444","role":"authenticated"}';

select extensions.is(
  jsonb_typeof(public.rpc_create_invite_v1('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'parent') -> 'token'),
  'string',
  'an owner can issue an invite token');

-- The token is the fixture; accepting is what the invited parent does.
reset role;
insert into public.family_invites (family_id, email, role, token_hash, expires_at, created_by)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '', 'parent',
        extensions.digest('invite-token-for-the-other-parent', 'sha256'),
        now() + interval '1 hour', '44444444-4444-4444-4444-444444444444');

set local role authenticated;
set local request.jwt.claims = '{"sub":"55555555-5555-5555-5555-555555555555","role":"authenticated"}';

select extensions.is(
  (public.rpc_accept_invite_v1('invite-token-for-the-other-parent')) ->> 'role',
  'parent',
  'the invited parent joins with the role on the invite');

reset role;
select extensions.is(
  (select count(*)::int from public.family_memberships
    where family_id = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa'
      and user_id = '55555555-5555-5555-5555-555555555555'
      and status = 'active'),
  1,
  'the membership is active and singular');

-- ---------------------------------------------------------------------------
-- invite failure modes, each with its own sentence in the app
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"55555555-5555-5555-5555-555555555555","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_accept_invite_v1('invite-token-for-the-other-parent')$$,
  'PT409', 'CONFLICT_STATE',
  'reusing a spent token is a conflict, not a silent second membership');

select extensions.throws_ok(
  $$select public.rpc_accept_invite_v1('this-token-was-never-issued')$$,
  'PT404', 'NOT_FOUND',
  'an unknown token is not found');

reset role;
insert into public.family_invites (family_id, email, role, token_hash, expires_at, created_by)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '', 'parent',
        extensions.digest('expired-token-for-the-other-parent', 'sha256'),
        now() - interval '1 minute', '44444444-4444-4444-4444-444444444444');

set local role authenticated;
set local request.jwt.claims = '{"sub":"55555555-5555-5555-5555-555555555555","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_accept_invite_v1('expired-token-for-the-other-parent')$$,
  'PT410', 'EXPIRED',
  'an expired token says expired, not not-found');

select * from extensions.finish();
rollback;
