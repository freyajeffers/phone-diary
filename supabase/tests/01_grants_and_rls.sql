-- 01 — grant floor and RLS posture (§17.2, §17.3)
-- Fails loudly if any client write path exists. Run after all migrations.

\set ON_ERROR_STOP on

do $$
declare
  v_bad text;
begin
  -- 1. No INSERT/UPDATE/DELETE/TRUNCATE/REFERENCES/TRIGGER for API roles
  select string_agg(distinct g.grantee || ':' || g.privilege_type || ':' || g.table_name, ', ')
    into v_bad
  from information_schema.role_table_grants g
  where g.table_schema = 'public'
    and g.grantee in ('anon', 'authenticated')
    and g.privilege_type in ('INSERT', 'UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER');

  if v_bad is not null then
    raise exception 'client write grants present: %', v_bad;
  end if;

  -- 2. RLS enabled on every public table
  select string_agg(c.relname, ', ')
    into v_bad
  from pg_class c
  join pg_namespace n on n.oid = c.relnamespace
  where n.nspname = 'public'
    and c.relkind = 'r'
    and not c.relrowsecurity;

  if v_bad is not null then
    raise exception 'RLS not enabled on: %', v_bad;
  end if;

  -- 3. No permissive write policy anywhere
  select string_agg(p.tablename || ':' || p.cmd, ', ')
    into v_bad
  from pg_policies p
  where p.schemaname = 'public'
    and p.cmd <> 'SELECT';

  if v_bad is not null then
    raise exception 'write policy present: %', v_bad;
  end if;

  -- 4. anon holds no table privilege at all
  select string_agg(distinct g.table_name || ':' || g.privilege_type, ', ')
    into v_bad
  from information_schema.role_table_grants g
  where g.table_schema = 'public' and g.grantee = 'anon';

  if v_bad is not null then
    raise exception 'anon has table privileges: %', v_bad;
  end if;

  raise notice 'PASS 01: no client write grants, RLS on every table, no write policies, anon denied';
end $$;
