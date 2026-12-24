-- 63f -- KB-S0-1B2 follow-up: every SECURITY DEFINER function runs on a pinned,
-- closed search_path, and the timezone helpers answer instead of raising.
--
-- A SECURITY DEFINER function runs as its owner, so the schema names it resolves
-- must be the ones the body was written against, not whatever the caller left in
-- the session's search_path. A caller who can create a schema and put it first
-- would otherwise choose which `devices` an audit write reads.
--
-- Supabase's own components (auth, storage, vault, net, pgbouncer, the functions
-- server, realtime, graphql) are the platform's code, not ours: their pins are
-- their business, and a migration that rewrote them would be undone by the next
-- platform upgrade. They are excluded by schema, never by function name, so a
-- new function of ours cannot hide behind the exemption.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(4);

-- 1. No definer function of ours runs on the caller's search_path.
select extensions.is(
  (select coalesce(
            array_agg(n.nspname || '.' || p.proname || '(' ||
                      pg_get_function_identity_arguments(p.oid) || ')' order by 2)
            filter (where not exists (
              select 1 from unnest(p.proconfig) c where c like 'search_path=%'
            )),
            '{}'::text[])
     from pg_proc p join pg_namespace n on n.oid = p.pronamespace
    where p.prosecdef
      and n.nspname not in ('pg_catalog', 'information_schema',
                           'auth', 'storage', 'vault', 'net', 'extensions', 'pgbouncer',
                           'supabase_functions', 'realtime', 'graphql')),
  '{}'::text[],
  'every SECURITY DEFINER function has an explicit search_path');

-- 2. The pin is a closed list: public (the schema the bodies are written in)
--    and/or pg_catalog, with pg_catalog first where both are named. pg_temp is
--    not accepted any more: naming it puts it ahead of public, and omitting it
--    from an explicit list does not remove the implicit lookup either, so
--    `pg_catalog, public` is the closed form (R9-PG-06). Nothing else rides
--    along, so a function cannot quietly keep resolving against extensions or a
--    schema a caller can write to.
select extensions.is(
  (select coalesce(
            array_agg(n.nspname || '.' || p.proname order by 2)
            filter (where not (replace(array_to_string(p.proconfig, '; '), '"', '')
                                 ~ '(^|; )search_path=(public|pg_catalog|pg_catalog, public)(;|$)')),
            '{}'::text[])
     from pg_proc p join pg_namespace n on n.oid = p.pronamespace
    where p.prosecdef
      and n.nspname not in ('pg_catalog', 'information_schema',
                           'auth', 'storage', 'vault', 'net', 'extensions', 'pgbouncer',
                           'supabase_functions', 'realtime', 'graphql')),
  '{}'::text[],
  'each pin is public/pg_catalog, pg_catalog first, never a caller-writable extra schema');

-- 3. A typo in a zone name is answered, not raised: the helper exists for the
--    callers that cannot catch.
select extensions.is(
  public.pd_safe_timezone('Not/AZone'),
  'UTC',
  'an unknown zone falls back to UTC instead of raising');

-- 4. A known zone still converts exactly as the raw cast would.
select extensions.is(
  (now() at time zone public.pd_safe_timezone('Europe/Berlin'))::date
    = (now() at time zone 'Europe/Berlin')::date,
  true,
  'a known zone converts exactly as the raw cast would');

select * from extensions.finish();
rollback;
