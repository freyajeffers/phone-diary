-- 0004 — close Supabase's default privileges for API roles
--
-- Finding: on a hosted project, `postgres` carries a default ACL granting
-- anon and authenticated `arwdDxtm` on every table they create, and the same
-- for sequences and functions. That means each new table is born world-
-- writable until an explicit REVOKE runs.
--
-- Migrations 0002 and 0003 revoke per object, which is why the grant-floor
-- test passes today. This migration removes the trap for objects created
-- later by the same role.
--
-- Note: defaults for `supabase_admin` (objects created from the dashboard)
-- cannot be altered from here; per-object revokes remain mandatory and the
-- test suite is the control that catches a miss.

do $$
begin
  execute 'alter default privileges for role postgres in schema public '
       || 'revoke all on tables from anon, authenticated';
  execute 'alter default privileges for role postgres in schema public '
       || 'revoke all on sequences from anon, authenticated';
  execute 'alter default privileges for role postgres in schema public '
       || 'revoke all on functions from anon, authenticated';
  raise notice 'default privileges closed for role postgres';
exception
  when insufficient_privilege then
    raise notice 'cannot alter default privileges for postgres: %', sqlerrm;
  when undefined_object then
    raise notice 'role postgres not visible from this session';
end $$;
