-- 91 — Supabase Advisor hygiene: pinned search_path, no duplicate archive index,
--      and no anon/authenticated EXECUTE grants on SECURITY DEFINER trigger functions.
-- pgTAP: run with `supabase test db` (or tools/migrate/run-isolated.sh)

begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(4);

-- 1. Zero non-extension functions in `public` have a mutable search_path.
select extensions.is(
  (
    select count(*)::int
    from pg_proc p
    join pg_namespace n on n.oid = p.pronamespace
    where n.nspname = 'public'
      and p.prokind = 'f'
      and not exists (
        select 1
        from pg_depend d
        where d.objid = p.oid
          and d.deptype = 'e'
      )
      and (
        p.proconfig is null
        or not exists (
          select 1 from unnest(p.proconfig) cfg where cfg like 'search_path=%'
        )
      )
  ),
  0,
  'every non-extension function in public has search_path pinned');

-- 2. Duplicate archived_device_events index is gone while canonical index remains.
select extensions.ok(
  to_regclass('public.archived_device_events_device_id_observed_at_idx') is null,
  'duplicate archived_device_events_device_id_observed_at_idx is dropped');

select extensions.ok(
  to_regclass('public.archived_device_events_device_time_idx') is not null,
  'canonical archived_device_events_device_time_idx remains');

-- 3. None of the 7 SECURITY DEFINER trigger functions are executable by anon or authenticated.
select extensions.is(
  (
    select count(*)::int
    from pg_proc p
    join pg_namespace n on n.oid = p.pronamespace
    where n.nspname = 'public'
      and p.proname in (
        'pd_command_requires_cosign',
        'pd_deletion_approval_needs_cosign',
        'pd_device_profile_default',
        'pd_guard_action_challenge',
        'pd_guard_archive_write',
        'pd_guard_last_owner',
        'pd_usage_bumps_shared_budget'
      )
      and (
        has_function_privilege('anon', p.oid, 'EXECUTE')
        or has_function_privilege('authenticated', p.oid, 'EXECUTE')
      )
  ),
  0,
  'SECURITY DEFINER trigger functions are not executable by anon or authenticated');

select * from extensions.finish();
rollback;
