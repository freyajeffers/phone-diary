-- 84 — the embedder is sandboxed: NOBYPASSRLS, no table access, no way to escalate
-- (R12-SC-05).
--
-- `pd_embed_worker` has existed since KB-S0-1A3 (NOBYPASSRLS, NOINHERIT, NOLOGIN, no
-- table access) and was made reachable by PostgREST in 20261213120000. What neither
-- migration asserted is the whole of the role: a role is not least-privilege because its
-- attributes were right the day it was created. This file re-states every attribute that
-- matters, checks the ones it cannot restate, and pins the grants to CONNECT + USAGE +
-- the two job functions.
--
-- Two things this file deliberately does not do, because they would break the worker or
-- buy nothing:
--
--   * FORCE ROW LEVEL SECURITY on the tables the job functions touch. Those functions are
--     SECURITY DEFINER and run as their owner; forcing RLS would subject them to policies
--     written for parents and devices, and the embedder would see nothing. The guarantee
--     that the worker cannot bypass a policy is that it owns no table and holds no table
--     privilege at all (asserted here and in supabase/tests/84_embed_role_sandbox.sql).
--   * Revoking PUBLIC's execute on the functions that carry it. pd_embed_worker is a
--     member of PUBLIC like every role, so its surface there is exactly `anon`'s surface:
--     removing it from the worker alone would change nothing about who can call what, and
--     rewriting those ACLs would change everything else.
--
-- Idempotent: every statement re-states a state and none depends on a prior one having
-- been skipped. On a database where the migration role is not a superuser (Supabase's
-- `postgres`), the attribute restatement is refused by Postgres itself; the state is
-- then checked instead of assumed, and a BYPASSRLS that could not be cleared fails the
-- migration rather than passing quietly.
do $$
begin
  if not exists (select 1 from pg_roles where rolname = 'pd_embed_worker') then
    raise notice 'no pd_embed_worker role: nothing to sandbox';
    return;
  end if;

  begin
    execute 'alter role pd_embed_worker nobypassrls nosuperuser nocreatedb nocreaterole
             noinherit nologin noreplication';
  exception
    when insufficient_privilege then
      raise notice 'cannot restate pd_embed_worker''s attributes from this session (not a superuser): checking them instead';
  end;

  -- The one attribute that must never be true, whoever had to set it.
  if (select rolbypassrls from pg_roles where rolname = 'pd_embed_worker') then
    raise exception 'pd_embed_worker has BYPASSRLS and this session cannot clear it: run ALTER ROLE pd_embed_worker NOBYPASSRLS as a superuser';
  end if;
end $$;

-- No membership of its own: a NOINHERIT role that is a member of something can still
-- `SET ROLE` into it, which would make the attribute list above decorative. (The rows that
-- grant the worker *to* authenticator are the other direction and are what PostgREST
-- needs.)
do $$
begin
  if exists (
    select 1 from pg_auth_members
     where member = 'pd_embed_worker'::regrole
  ) then
    raise exception 'pd_embed_worker is a member of another role: it could SET ROLE into it';
  end if;
end $$;

-- CONNECT on its database and USAGE on its schema, nothing more. CREATE on `public` would
-- let it make a table it owns, and an owner is exempt from its own policies.
do $$
begin
  if exists (select 1 from pg_roles where rolname = 'pd_embed_worker') then
    execute 'revoke all on database ' || quote_ident(current_database()) || ' from pd_embed_worker';
    execute 'grant connect on database ' || quote_ident(current_database()) || ' to pd_embed_worker';
    execute 'revoke create on schema public from pd_embed_worker';
    execute 'grant usage on schema public to pd_embed_worker';
  end if;
exception
  when insufficient_privilege then
    raise notice 'cannot restate database/schema grants for pd_embed_worker: %', sqlerrm;
end $$;

-- No DML on any relation: the worker writes through two SECURITY DEFINER functions, so a
-- direct grant on a table would be a second door around the policy that guards it.
do $$
declare
  t record;
begin
  if not exists (select 1 from pg_roles where rolname = 'pd_embed_worker') then
    return;
  end if;
  for t in
    select c.oid::regclass as name
      from pg_class c
      join pg_namespace n on n.oid = c.relnamespace
     where n.nspname = 'public' and c.relkind in ('r', 'p', 'v', 'm', 'f', 'S')
  loop
    execute format('revoke all on %s from pd_embed_worker', t.name);
  end loop;
  if exists (
    select 1 from pg_class c
      join pg_namespace n on n.oid = c.relnamespace
     where n.nspname = 'public'
       and has_table_privilege('pd_embed_worker', c.oid, 'SELECT,INSERT,UPDATE,DELETE')
  ) then
    raise exception 'pd_embed_worker still holds a table privilege';
  end if;
end $$;

-- And the two functions it exists for, granted explicitly: `create or replace` in a later
-- migration preserves the ACL, but a rebuilt function is exactly how a grant goes missing
-- (the repository has been bitten by the reverse once already).
do $$
begin
  if exists (select 1 from pg_roles where rolname = 'pd_embed_worker') then
    if exists (
      select 1 from pg_proc p join pg_namespace n on n.oid = p.pronamespace
       where n.nspname = 'public' and p.proname = 'job_unembedded_events_v1'
    ) then
      execute 'grant execute on function public.job_unembedded_events_v1(integer) to pd_embed_worker';
    end if;
    if exists (
      select 1 from pg_proc p join pg_namespace n on n.oid = p.pronamespace
       where n.nspname = 'public' and p.proname = 'job_set_event_embedding_v1'
    ) then
      execute 'grant execute on function public.job_set_event_embedding_v1(uuid, vector) to pd_embed_worker';
    end if;
  end if;
end $$;

-- A tripwire, not a failure: ownership is what would defeat NOBYPASSRLS (an owner is
-- exempt from its own policies unless the table is forced), so a future object owned by
-- the worker should be seen before it is trusted.
do $$
declare
  owned int;
begin
  if exists (select 1 from pg_roles where rolname = 'pd_embed_worker') then
    select count(*) into owned from pg_shdepend
     where refclassid = 'pg_authid'::regclass
       and refobjid = 'pd_embed_worker'::regrole
       and deptype = 'o';
    if owned > 0 then
      raise warning 'pd_embed_worker owns % object(s): an owner is exempt from its own RLS policies', owned;
    end if;
  end if;
end $$;
