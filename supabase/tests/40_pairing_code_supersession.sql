-- 40 — a second pairing code retires the first, and only for the parent who asked
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(6);

-- ---------------------------------------------------------------------------
-- fixtures: two parents in one family, and a phone that will enrol
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('22222222-2222-2222-2222-222222222222'),
  ('33333333-3333-3333-3333-333333333333');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent A'),
  ('22222222-2222-2222-2222-222222222222', 'Parent B'),
  ('33333333-3333-3333-3333-333333333333', 'Phone');

insert into public.families (id, name, created_by) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Supersession Family',
   '11111111-1111-1111-1111-111111111111');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active'),
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '22222222-2222-2222-2222-222222222222', 'parent', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- the parent asks twice; the other parent asks once
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

create temporary table codes as
select 'a' as label,
       public.rpc_create_pairing_code_v1('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa') ->> 'code' as code;

insert into codes
select 'b', public.rpc_create_pairing_code_v1('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa') ->> 'code';

set local request.jwt.claims = '{"sub":"22222222-2222-2222-2222-222222222222","role":"authenticated"}';
insert into codes
select 'other', public.rpc_create_pairing_code_v1('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa') ->> 'code';

reset role;
select extensions.is(
  (select count(*)::int from public.enrollment_sessions
    where family_id = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa'
      and created_by = '11111111-1111-1111-1111-111111111111'
      and consumed_at is null and expires_at > now()),
  1,
  'two requests from one parent leave exactly one live code');

select extensions.is(
  (select count(*)::int from public.enrollment_sessions
    where family_id = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa'
      and created_by = '22222222-2222-2222-2222-222222222222'
      and consumed_at is null and expires_at > now()),
  1,
  'the other parent''s code is untouched — retiring is per caller');

select extensions.is(
  (select count(*)::int from public.enrollment_sessions
    where family_id = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa'
      and consumed_at is null and expires_at <= now()),
  1,
  'the superseded code is retired by expiry, not deleted, so the record survives');

-- ---------------------------------------------------------------------------
-- the retired code cannot pair; the newest can
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"33333333-3333-3333-3333-333333333333","role":"authenticated","is_anonymous":true}';

select extensions.throws_ok(
  format($$select public.rpc_enroll_device_v1(%L, 'Phone', '-----BEGIN PUBLIC KEY-----MIIBtestkeymaterialplaceholder-----END PUBLIC KEY-----', 'aa:bb:cc:dd:ee:ff:00:11', 'install-supersede')$$,
         (select code from codes where label = 'a')),
  'PT410', 'EXPIRED',
  'the code from before the reload is refused as expired');

select extensions.is(
  (public.rpc_enroll_device_v1(
     (select code from codes where label = 'b'),
     'Phone', '-----BEGIN PUBLIC KEY-----MIIBtestkeymaterialplaceholder-----END PUBLIC KEY-----', 'aa:bb:cc:dd:ee:ff:00:11', 'install-supersede')) ->> 'enrollment_state',
  'active',
  'the newest code pairs the phone');

-- Counting sessions is an internal-state check: the phone that just enrolled has no
-- SELECT on that table, which is the access model working.
reset role;
select extensions.is(
  (select count(*)::int from public.enrollment_sessions
    where family_id = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa'
      and consumed_at is not null),
  1,
  'exactly one code was spent');

select * from extensions.finish();
rollback;
