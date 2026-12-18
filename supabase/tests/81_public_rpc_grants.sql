-- 81 — no RPC is executable by PUBLIC except the deliberate attestation burn.
-- pgTAP: run with `npx supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(4);

select extensions.is(
  (select count(*)::int
   from pg_proc p
   join pg_namespace n on n.oid = p.pronamespace
   where n.nspname = 'public'
     and p.proname like 'rpc\_%'
     and exists (
       select 1 from aclexplode(p.proacl) a
       where a.grantee = 0 and a.privilege_type = 'EXECUTE'
     )
     and p.proname <> 'rpc_attestation_challenge_burn_v1'),
  0, 'no rpc_* carries PUBLIC execute outside the documented exception');

select extensions.ok(
  has_function_privilege('anon', 'public.rpc_attestation_challenge_burn_v1(text,timestamptz)', 'execute'),
  'the attestation burn remains intentionally reachable by anon');

select extensions.ok(
  not has_function_privilege('anon', 'public.rpc_call_log_v1(uuid,integer,integer)', 'execute'),
  'anon cannot execute the call-log reader');

select extensions.ok(
  has_function_privilege('authenticated', 'public.rpc_call_log_v1(uuid,integer,integer)', 'execute'),
  'authenticated keeps its explicit call-log grant');

rollback;
