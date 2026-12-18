-- Revoke implicit PUBLIC EXECUTE from the RPC surface.
--
-- Postgres grants EXECUTE to PUBLIC by default. The default-privileges migration
-- revokes from anon/authenticated but never from PUBLIC, so every rpc_* carried a
-- PUBLIC execute entry even though each function checks the caller and refused
-- anonymous calls. The one deliberate exception is the attestation challenge burn,
-- which an unenrolled phone must reach with the anon key.
--
-- Revoking PUBLIC does not remove the explicit authenticated grants; it only
-- removes the default that made anon able to attempt every call.

do $$
declare
  r record;
begin
  for r in
    select p.oid::regprocedure as sig
    from pg_proc p
    join pg_namespace n on n.oid = p.pronamespace
    where n.nspname = 'public'
      and p.proname like 'rpc\_%'
      and exists (
        select 1
        from aclexplode(p.proacl) a
        where a.grantee = 0
          and a.privilege_type = 'EXECUTE'
      )
      and p.proname <> 'rpc_attestation_challenge_burn_v1'
  loop
    execute format('revoke execute on function %s from public', r.sig);
  end loop;
end;
$$;
