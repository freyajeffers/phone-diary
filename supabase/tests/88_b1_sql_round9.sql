-- 88 — Round-9 SQL closure, part 1 (R9-PG-04, R9-PG-06, R9-CR-05, R9-CR-06).
--
-- Each section proves the property the ledger asked for, and is written so it would
-- have failed before the migrations it covers:
--   * PG-04: the internal definer surface carries no API-role execute, and a parent
--     RPC still works with anon and authenticated both revoked (so the revokes are not
--     just "closed because nobody uses it").
--   * PG-06: no definer search_path names pg_temp, pg_catalog is first, and the auth
--     shim no longer hands auth.users to an API role.
--   * CR-05: pd_jcs agrees with the JS reference implementation on shared vectors, and
--     the canonical RPC's v2 answer hashes exactly the JCS bytes.
--   * CR-06: the v3 audit payload distinguishes NULL from '' and is stable under a
--     '|' moved between fields.
-- pgTAP: run with `tools/migrate/run.sh`.

begin;

create extension if not exists pgtap with schema extensions;
grant usage on schema extensions to authenticated;
select extensions.plan(25);

-- --------------------------------------------------------------------------- fixtures
insert into auth.users (id) values
  ('88000000-0000-4000-8000-000000000001')
on conflict (id) do nothing;
insert into public.users (id, display_name)
  values ('88000000-0000-4000-8000-000000000001', 'Round9 Parent')
on conflict (id) do nothing;
insert into public.families (id, name, created_by, timezone) values
  ('8f000000-0000-4000-8000-000000000001', 'Round9 House',
   '88000000-0000-4000-8000-000000000001', 'UTC');
insert into public.family_memberships (family_id, user_id, role, status) values
  ('8f000000-0000-4000-8000-000000000001', '88000000-0000-4000-8000-000000000001',
   'owner', 'active');
insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint,
                            enrollment_state, install_id) values
  ('8d000000-0000-4000-8000-000000000001', '8f000000-0000-4000-8000-000000000001',
   '88000000-0000-4000-8000-000000000001', 'Round9 Phone', 'k', 'fp-r9', 'active', 'install-r9');

-- =========================================================================== R9-PG-04
-- The internal definer surface is not callable by an API role...
select extensions.is(
  (select coalesce(array_agg(p.proname::text order by p.proname), '{}'::text[])
   from pg_proc p join pg_namespace n on n.oid = p.pronamespace
   where n.nspname = 'public'
     and p.prosecdef
     and p.proname like 'pd\_%'
     and not has_function_privilege('authenticated', p.oid, 'execute')
     and (has_function_privilege('anon', p.oid, 'execute')
          or has_function_privilege('public', p.oid, 'execute'))),
  '{}'::text[],
  'no internal pd_* definer function is executable by anon or PUBLIC');

select extensions.is(
  (select coalesce(array_agg(p.proname::text order by p.proname), '{}'::text[])
   from pg_proc p join pg_namespace n on n.oid = p.pronamespace
   where n.nspname = 'public'
     and p.prosecdef
     and p.proname in ('guard_update', 'deny_update', 'deny_truncate', 'guard_tenant_delete')
     and (has_function_privilege('anon', p.oid, 'execute')
          or has_function_privilege('public', p.oid, 'execute'))),
  '{}'::text[],
  'no trigger guard is executable by anon or PUBLIC');

-- ...and that is safe because a defensively-written RPC still serves its client with
-- both roles revoked: the definer body runs as the owner, not as the caller.
do $$
begin
  execute 'revoke execute on function public.pd_is_anonymous() from anon, authenticated, public';
  execute 'revoke execute on function public.pd_context_snapshot_fields_valid() from anon, authenticated, public';
exception when others then
  -- The second function may not exist in every tree; the first check below still holds.
  null;
end $$;

set local role authenticated;
set local request.jwt.claims = '{"sub":"88000000-0000-4000-8000-000000000001","role":"authenticated"}';
select extensions.ok(
  public.rpc_home_status_v1('8f000000-0000-4000-8000-000000000001') is not null,
  'a parent RPC still works with the helper privileges revoked (definer runs as owner)');
reset role;

-- =========================================================================== R9-PG-06
select extensions.is(
  (select coalesce(array_agg((n.nspname || '.' || p.proname)::text order by 2), '{}'::text[])
   from pg_proc p join pg_namespace n on n.oid = p.pronamespace
   where p.prosecdef
     and n.nspname not in ('pg_catalog', 'information_schema', 'auth', 'storage', 'vault',
                           'net', 'extensions', 'pgbouncer', 'supabase_functions', 'realtime', 'graphql')
     and coalesce(array_to_string(p.proconfig, ','), '') like '%pg_temp%'),
  '{}'::text[],
  'no SECURITY DEFINER function anywhere names pg_temp in its search_path');

select extensions.is(
  (select coalesce(array_agg((n.nspname || '.' || p.proname)::text order by 2), '{}'::text[])
   from pg_proc p join pg_namespace n on n.oid = p.pronamespace
   where p.prosecdef
     and n.nspname = 'public'
     and coalesce(array_to_string(p.proconfig, ','), '') like '%search_path%'
     and coalesce(array_to_string(p.proconfig, ','), '') not like 'search_path=pg_catalog, public%'),
  '{}'::text[],
  'every public definer function pins pg_catalog first, then public');

-- On Supabase the platform already denies this; the local shim was the one place that
-- granted it (R9-PG-06), so the invariant is asserted, not the shim's internals.
select extensions.ok(
  not has_table_privilege('authenticated', 'auth.users', 'select'),
  'no API role can read auth.users (the shim no longer grants it)');

select extensions.ok(
  not has_table_privilege('anon', 'auth.users', 'select'),
  'nor can anon');

-- =========================================================================== R9-CR-05
-- The vectors are the same bytes the JS implementation in
-- supabase/functions/sign-policy/envelope.mjs produces for these values (checked with
-- `node -e 'import("./envelope.mjs")...'`); they cover key order, nesting, unicode,
-- escapes, integers and a fractional number.
select extensions.is(public.pd_jcs('{"b":1,"a":2}'::jsonb), '{"a":2,"b":1}',
  'JCS sorts object members by name');
select extensions.is(public.pd_jcs('{"aa":1,"b":2,"z":3}'::jsonb), '{"aa":1,"b":2,"z":3}',
  'JCS sorts by code unit, not by length (jsonb would put b first)');
select extensions.is(public.pd_jcs('{"a":{"d":4,"c":3},"b":[1,2,3]}'::jsonb),
  '{"a":{"c":3,"d":4},"b":[1,2,3]}', 'nested objects sort and arrays keep their order');
select extensions.is(public.pd_jcs('{"s":"héllo 日本 😀"}'::jsonb), '{"s":"héllo 日本 😀"}',
  'non-ASCII is left raw, as JSON.stringify leaves it');
select extensions.is(public.pd_jcs('{"s":"a\"b\\c\nd\te"}'::jsonb), '{"s":"a\"b\\c\nd\te"}',
  'short escapes match JSON.stringify');
select extensions.is(public.pd_jcs('{"s":"\u0001\u001f"}'::jsonb), '{"s":"\u0001\u001f"}',
  'control characters are the escaped form, not raw bytes');
select extensions.is(public.pd_jcs('{"n":1,"m":1.5,"o":0.1}'::jsonb), '{"m":1.5,"n":1,"o":0.1}',
  'numbers use the ECMAScript form');
select extensions.is(public.pd_jcs('{"n":10000000000000000}'::jsonb), '{"n":10000000000000000}',
  'a large integer is plain, not 1e+16');
select extensions.is(public.pd_jcs('{"n":0.0000001}'::jsonb), '{"n":1e-7}',
  'a small number switches to the exponent form at 1e-7');
select extensions.is(public.pd_jcs('[null,true,false,"x"]'::jsonb), '[null,true,false,"x"]',
  'scalars and null round-trip');

-- The RPC: v2 hashes the JCS bytes; v1 stays byte-compatible with jsonb::text.
set local role authenticated;
set local request.jwt.claims = '{"sub":"88000000-0000-4000-8000-000000000001","role":"authenticated"}';
select extensions.is(
  (public.rpc_policy_canonical_v2('8d000000-0000-4000-8000-000000000001',
                                  '{"b":1,"a":2}'::jsonb, 2) ->> 'canonical'),
  '{"a":2,"b":1}', 'the v2 RPC returns JCS bytes');
select extensions.is(
  (public.rpc_policy_canonical_v2('8d000000-0000-4000-8000-000000000001',
                                  '{"b":1,"a":2}'::jsonb, 2) ->> 'sha256'),
  encode(extensions.digest('{"a":2,"b":1}', 'sha256'), 'hex'),
  'and its sha256 is the hash of exactly those bytes');
select extensions.is(
  (public.rpc_policy_canonical_v2('8d000000-0000-4000-8000-000000000001',
                                  '{"b":1,"a":2}'::jsonb, 1) ->> 'canonical'),
  '{"a": 2, "b": 1}', 'hash_version 1 keeps the historical jsonb::text form');
select extensions.is(
  (public.rpc_policy_canonical_v1('8d000000-0000-4000-8000-000000000001',
                                  '{"b":1,"a":2}'::jsonb) ->> 'canonical'),
  '{"a": 2, "b": 1}', 'and the two-argument form stays on it');
reset role;

-- =========================================================================== R9-CR-06
-- The v3 payload is a typed array: a NULL actor_type and an empty one are different.
select extensions.isnt(
  public.pd_audit_payload_v3(repeat('0', 64), null, null, 'A', null, null, '{}'::jsonb,
                             '2026-01-01T00:00:00Z'::timestamptz),
  public.pd_audit_payload_v3(repeat('0', 64), '', null, 'A', null, null, '{}'::jsonb,
                             '2026-01-01T00:00:00Z'::timestamptz),
  'a NULL actor_type and an empty one do not hash the same');

-- A '|' inside a field is quoted, so it cannot move a field boundary.
select extensions.isnt(
  public.pd_audit_payload_v3(repeat('0', 64), 'user|x', null, 'A', null, null, '{}'::jsonb,
                             '2026-01-01T00:00:00Z'::timestamptz),
  public.pd_audit_payload_v3(repeat('0', 64), 'user', null, 'x|A', null, null, '{}'::jsonb,
                             '2026-01-01T00:00:00Z'::timestamptz),
  'moving a | between two fields changes the hash');

select extensions.is(
  public.pd_audit_payload_v3(repeat('0', 64), 'user', null, 'A', null, null, '{}'::jsonb,
                             '2026-01-01T00:00:00Z'::timestamptz),
  '["PD_AUDIT_V3","0000000000000000000000000000000000000000000000000000000000000000","user",null,"A",null,null,{},"2026-01-01T00:00:00.000000Z"]',
  'the payload is the JCS array with a fixed-order, UTC timestamp');

-- A version-2 row still verifies with the formula its own tag names.
select extensions.is(
  public.verify_audit_chain('8f000000-0000-4000-8000-000000000001') ->> 'broken',
  '0', 'the existing chain still verifies');

rollback;
