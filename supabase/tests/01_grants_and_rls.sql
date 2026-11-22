-- 01 — grant floor and RLS posture (§17.2, §17.3)
-- pgTAP: run with `npx supabase test db`
begin;

create extension if not exists pgtap with schema extensions;

select extensions.plan(6);

select extensions.is(
  (select count(*)::int
     from information_schema.role_table_grants
    where table_schema = 'public'
      and grantee in ('anon', 'authenticated')
      and privilege_type in ('INSERT', 'UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER')),
  0,
  'no client write grants on any public table');

select extensions.is(
  (select count(*)::int
     from pg_class c
     join pg_namespace n on n.oid = c.relnamespace
    where n.nspname = 'public' and c.relkind = 'r' and not c.relrowsecurity),
  0,
  'RLS enabled on every public table');

select extensions.is(
  (select count(*)::int
     from pg_policies
    where schemaname = 'public' and cmd <> 'SELECT'),
  0,
  'no permissive write policy exists');

select extensions.is(
  (select count(*)::int
     from information_schema.role_table_grants
    where table_schema = 'public' and grantee = 'anon'),
  0,
  'anon holds no table privileges at all');

select extensions.is(
  (select count(*)::int
     from pg_default_acl d
    where d.defaclrole = 'postgres'::regrole
      and d.defaclobjtype = 'r'
      and d.defaclnamespace = 'public'::regnamespace
      and d.defaclacl::text like '%anon=%'
      and d.defaclacl::text like '%arwdDxtm%'),
  0,
  'public-schema defaults grant API roles nothing on new tables');

-- The `storage` schema legitimately carries Supabase's own grants for the
-- Storage API; it is not ours to change and holds no application tables.

-- Behavioural check: the ACL above is metadata. This creates a table and
-- inspects the grants it actually received.
create table public._probe_acl (id int);

select extensions.is(
  (select count(*)::int
     from information_schema.role_table_grants
    where table_schema = 'public'
      and table_name = '_probe_acl'
      and grantee in ('anon', 'authenticated')),
  0,
  'a freshly created table starts with no API-role grants');

select * from extensions.finish();

rollback;
