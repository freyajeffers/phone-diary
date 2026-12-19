-- 45 — one person, one account: a second sign-in method claims the first one's family
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(8);

-- The same person, signed in twice: an older magic-link account that owns a household,
-- and a newer Google account made a minute ago by clicking "Continue with Google".
insert into auth.users (id, email, email_confirmed_at, created_at) values
  ('aaaa1111-0000-0000-0000-000000000001', 'Parent@Example.com', now() - interval '2 days', now() - interval '2 days'),
  ('bbbb2222-0000-0000-0000-000000000002', 'parent@example.com', now(), now()),
  ('cccc3333-0000-0000-0000-000000000003', 'unconfirmed@example.com', null, now());

insert into public.users (id, display_name) values
  ('aaaa1111-0000-0000-0000-000000000001', 'Parent'),
  ('bbbb2222-0000-0000-0000-000000000002', 'Parent'),
  ('cccc3333-0000-0000-0000-000000000003', 'Unconfirmed');

insert into public.families (id, name, created_by) values
  ('dddd4444-0000-0000-0000-000000000004', 'The Winslow household',
   'aaaa1111-0000-0000-0000-000000000001');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('dddd4444-0000-0000-0000-000000000004', 'aaaa1111-0000-0000-0000-000000000001', 'owner', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- The Google account signs in and asks for what belongs to its address.
set local role authenticated;
set local request.jwt.claims = '{"sub":"bbbb2222-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.is(
  (public.rpc_claim_same_email_v1()) ->> 'linked',
  'true',
  'the newer account claims the household of its own address');

reset role;
select extensions.is(
  (select count(*)::int from public.family_memberships
    where family_id = 'dddd4444-0000-0000-0000-000000000004'
      and user_id = 'bbbb2222-0000-0000-0000-000000000002'),
  1,
  'the Google account is now a member of the family it could not see');

select extensions.is(
  (select count(*)::int from public.family_memberships
    where user_id = 'aaaa1111-0000-0000-0000-000000000001'),
  0,
  'and the duplicate row no longer holds a membership');

select extensions.is(
  (select created_by from public.families where id = 'dddd4444-0000-0000-0000-000000000004'),
  'bbbb2222-0000-0000-0000-000000000002'::uuid,
  'the family records the account the parent actually signs in with');

-- The address is matched case-insensitively: addresses differ in case, people do not.
select extensions.is(
  (public.rpc_claim_same_email_v1()) ->> 'reason',
  'nothing-to-claim',
  'asking twice does not claim to have done anything');

select extensions.is(
  (select count(*)::int from public.family_memberships where user_id = 'bbbb2222-0000-0000-0000-000000000002'),
  1,
  'and does not duplicate the membership');

-- An unconfirmed address proves nothing and may claim nothing.
set local role authenticated;
set local request.jwt.claims = '{"sub":"cccc3333-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.is(
  (public.rpc_claim_same_email_v1()) ->> 'reason',
  'unconfirmed',
  'an unconfirmed address claims nothing');

reset role;
insert into auth.users (id, email, email_confirmed_at) values
  ('eeee5555-0000-0000-0000-000000000005', 'someone.else@example.com', now());

set local role authenticated;
set local request.jwt.claims = '{"sub":"eeee5555-0000-0000-0000-000000000005","role":"authenticated"}';

select extensions.is(
  (public.rpc_claim_same_email_v1()) ->> 'reason',
  'no-duplicate',
  'a different address claims nothing');

select * from extensions.finish();
rollback;
