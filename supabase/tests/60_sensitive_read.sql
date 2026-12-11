-- 60 — sensitive reads leave an audit entry that cannot carry content
-- pgTAP: run with `npx supabase test db`
--
-- The property that matters is not "a row appears" but "the row cannot contain the
-- diary". That is enforced by the shape of the function: five scalar parameters, a closed
-- category list, two bounded integers, and a detail object built here. The assertions
-- below pin each of those, including a structural one — no jsonb argument exists to put
-- a sentence in.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(16);

insert into auth.users (id, email) values
  ('d1000000-0000-0000-0000-000000000001', 'owner@example.test'),
  ('d1000000-0000-0000-0000-000000000002', 'outsider@example.test');

insert into public.users (id, display_name) values
  ('d1000000-0000-0000-0000-000000000001', 'Owner'),
  ('d1000000-0000-0000-0000-000000000002', 'Outsider');

insert into public.families (id, name, created_by) values
  ('d2000000-0000-0000-0000-000000000001', 'Reading household',
   'd1000000-0000-0000-0000-000000000001'),
  ('d2000000-0000-0000-0000-000000000002', 'Another household',
   'd1000000-0000-0000-0000-000000000002');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('d2000000-0000-0000-0000-000000000001', 'd1000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('d2000000-0000-0000-0000-000000000002', 'd1000000-0000-0000-0000-000000000002', 'owner', 'active');

insert into public.devices (
  id, family_id, nickname, public_key_pem, key_fingerprint, enrollment_state
) values
  ('d3000000-0000-0000-0000-000000000001', 'd2000000-0000-0000-0000-000000000001',
   'Diary phone', 'key-a', 'fp-a', 'active'),
  ('d3000000-0000-0000-0000-000000000002', 'd2000000-0000-0000-0000-000000000002',
   'Other phone', 'key-b', 'fp-b', 'active');

-- ---------------------------------------------------------------------------
-- The shape of the writer
-- ---------------------------------------------------------------------------
select extensions.is(
  (select count(*)::int
   from pg_proc p
   join pg_namespace n on n.oid = p.pronamespace
   where n.nspname = 'public'
     and p.proname = 'rpc_log_sensitive_read_v1'
     and p.pronargs = 5),
  1,
  'one writer, five scalar arguments');

select extensions.is(
  (select count(*)::int
   from pg_proc p
   join pg_namespace n on n.oid = p.pronamespace
   where n.nspname = 'public'
     and p.proname = 'rpc_log_sensitive_read_v1'
     and p.proargtypes::oid[] && array[to_regtype('jsonb')::oid]),
  0,
  'there is no jsonb argument, so there is nowhere to put diary text');

select extensions.is(
  has_function_privilege(
    'anon', 'public.rpc_log_sensitive_read_v1(uuid, uuid, text, integer, integer)', 'EXECUTE'),
  false,
  'an anonymous caller cannot write into a family chain');

-- ---------------------------------------------------------------------------
-- A real read
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"d1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select public.rpc_log_sensitive_read_v1(
  'd2000000-0000-0000-0000-000000000001',
  'd3000000-0000-0000-0000-000000000001',
  'diary', 25) as first_read \gset

select extensions.is(
  (:'first_read'::jsonb ->> 'logged')::boolean,
  true,
  'an owner reading the diary is recorded');

select extensions.is(
  (public.rpc_log_sensitive_read_v1(
     'd2000000-0000-0000-0000-000000000001',
     'd3000000-0000-0000-0000-000000000001',
     'export', 480, 30) -> 'detail')::text,
  '{"rows": 480, "category": "export", "window_days": 30}',
  'the detail is built from the allowlist: category, rows, and the window when given');

set local request.jwt.claims = '{"sub":"d1000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.throws_ok(
  $$ select public.rpc_log_sensitive_read_v1(
       'd2000000-0000-0000-0000-000000000001',
       'd3000000-0000-0000-0000-000000000001', 'diary', 1) $$,
  'PT404', 'NOT_FOUND',
  'someone outside the family cannot write into its chain');

select extensions.throws_ok(
  $$ select public.rpc_log_sensitive_read_v1(
       'd2000000-0000-0000-0000-000000000002',
       'd3000000-0000-0000-0000-000000000001', 'diary', 1) $$,
  'PT404', 'NOT_FOUND',
  'a device from another family cannot be named in this family''s chain');

set local request.jwt.claims = '{"sub":"d1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.throws_ok(
  $$ select public.rpc_log_sensitive_read_v1(
       'd2000000-0000-0000-0000-000000000001',
       'd3000000-0000-0000-0000-000000000001', 'contacts', 1) $$,
  'PT400', 'VALIDATION_FAILED',
  'a category nobody defined is refused');

select extensions.throws_ok(
  $$ select public.rpc_log_sensitive_read_v1(
       'd2000000-0000-0000-0000-000000000001',
       'd3000000-0000-0000-0000-000000000001', 'diary', -1) $$,
  'PT400', 'VALIDATION_FAILED',
  'a negative row count is refused');

select extensions.throws_ok(
  $$ select public.rpc_log_sensitive_read_v1(
       'd2000000-0000-0000-0000-000000000001',
       'd3000000-0000-0000-0000-000000000001', 'diary', 2000000) $$,
  'PT400', 'VALIDATION_FAILED',
  'a row count past the product''s own ceiling is refused');

select extensions.throws_ok(
  $$ select public.rpc_log_sensitive_read_v1(
       'd2000000-0000-0000-0000-000000000001',
       'd3000000-0000-0000-0000-000000000001', 'diary', 1, 400) $$,
  'PT400', 'VALIDATION_FAILED',
  'a window longer than a year is refused');

reset role;

-- ---------------------------------------------------------------------------
-- What landed
-- ---------------------------------------------------------------------------
select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'd2000000-0000-0000-0000-000000000001'
      and action = 'READ_SENSITIVE_DATA'),
  2,
  'the two accepted reads are in the chain');

select extensions.is(
  (select detail ->> 'category' from public.audit_log
    where family_id = 'd2000000-0000-0000-0000-000000000001'
      and action = 'READ_SENSITIVE_DATA'
    order by created_at asc
    limit 1),
  'diary',
  'the entry names the read, not the content');

select extensions.is(
  (select count(*)::int
   from public.audit_log a, jsonb_object_keys(a.detail) k
   where a.family_id = 'd2000000-0000-0000-0000-000000000001'
     and a.action = 'READ_SENSITIVE_DATA'),
  5,
  'every entry carries exactly the allowlisted keys — two rows of two, one with a window');

select extensions.is(
  (select (public.verify_audit_chain('d2000000-0000-0000-0000-000000000001') ->> 'broken')::int),
  0,
  'the appended entries keep the chain verifiable');

select extensions.is(
  (select actor_id from public.audit_log
    where family_id = 'd2000000-0000-0000-0000-000000000001'
      and action = 'READ_SENSITIVE_DATA'
    order by created_at asc
    limit 1),
  'd1000000-0000-0000-0000-000000000001'::uuid,
  'the entry names the person who read, not the phone');

rollback;
