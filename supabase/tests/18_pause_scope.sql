-- 18 — pause scope: a pause is a policy rule, and emergency stays reachable
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(5);

-- ---------------------------------------------------------------------------
-- fixtures
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('33333333-3333-3333-3333-333333333333');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent'),
  ('33333333-3333-3333-3333-333333333333', 'Device user');

insert into public.families (id, name, created_by)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Pause Family', '11111111-1111-1111-1111-111111111111');

insert into public.family_memberships (family_id, user_id, role, status)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-0000-0000-0000-000000000081', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Pause Device', 'k', 'fp-pause', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

-- ---------------------------------------------------------------------------
select extensions.is(
  (public.rpc_validate_policy_v1(
     'dddddddd-0000-0000-0000-000000000081',
     '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}],"pause":{"scope":"all"}}}'::jsonb
   )) ->> 'valid',
  'true',
  'a policy may say a pause covers everything');

select extensions.is(
  (public.rpc_validate_policy_v1(
     'dddddddd-0000-0000-0000-000000000081',
     '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}],"pause":{"scope":"everything"}}}'::jsonb
   )) ->> 'valid',
  'false',
  'an unknown scope is an error, not something the device silently ignores');

select extensions.is(
  public.policy_pause_scope('{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]}}'::jsonb),
  'managed',
  'a policy that says nothing about pause keeps the narrow behaviour');

select extensions.is(
  public.policy_pause_scope('{"rules":{"pause":{"scope":"all"}}}'::jsonb),
  'all',
  'the scope is readable by the device');

select extensions.is(
  public.policy_pause_scope('null'::jsonb),
  'managed',
  'a null body falls back to the narrow scope instead of failing');

select * from extensions.finish();

rollback;
