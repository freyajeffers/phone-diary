-- 93 -- The family-deletion purge must keep its dynamic table names dynamic.
--
-- plpgsql_check constant-folds an inline FOREACH array as one identifier and reports a
-- false relation-not-found error. The migration builds the same ordered list through a
-- VALUES query; this contract keeps that repair from being reverted into the old shape.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(3);

select extensions.ok(
  position(
    'select array_agg(table_name order by ordinal) into v_tables'
    in pg_get_functiondef('public.process_family_deletion_v1(uuid)'::regprocedure)
  ) > 0,
  'family deletion builds its table list through a query before FOREACH');

select extensions.ok(
  position(
    'foreach v_table in array array['
    in lower(pg_get_functiondef('public.process_family_deletion_v1(uuid)'::regprocedure))
  ) = 0,
  'family deletion does not inline the constant-folded FOREACH array');

select extensions.ok(
  position(
    'if to_regclass(''public.'' || v_table) is null'
    in lower(pg_get_functiondef('public.process_family_deletion_v1(uuid)'::regprocedure))
  ) > 0,
  'family deletion still skips optional tables that are absent');

select * from extensions.finish();
rollback;
