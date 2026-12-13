-- 71 — the embedder is a role, not a key that bypasses every policy (R12-SC-05).
--
-- KB-S0-1A3 created `pd_embed_worker` as a NOBYPASSRLS, NOINHERIT role with execute on
-- exactly two job functions and nothing else. What it did not do is make the role
-- *reachable*: PostgREST authenticates as `authenticator` and then `set role`s to whatever
-- the JWT's role claim names, and it can only do that for a role it is a member of. So the
-- host timer went on using the service-role key — a credential that bypasses every policy
-- in the schema — to call two functions that a narrowly-scoped role could call instead.
--
-- This migration is the missing grant, and the assertions that go with it
-- (`supabase/tests/71_embed_worker_role.sql`) are deliberately about the negative space:
-- the role cannot read a table, cannot see around a policy, and cannot call anything except
-- the two job functions it exists for.
--
-- The grant is guarded: `authenticator` is a Supabase-managed role, and a clean-room
-- PostgreSQL built from these migrations may not have it. A migration that assumed it would
-- fail on a portability run without telling anyone anything interesting.
do $$
begin
  if exists (select 1 from pg_roles where rolname = 'authenticator') then
    execute 'grant pd_embed_worker to authenticator';
  else
    raise notice 'no authenticator role: grant pd_embed_worker to authenticator by hand';
  end if;
end $$;

-- `create or replace` preserves the ACL, so the revokes from the earlier card survive; these
-- are explicit anyway because a rebuilt function in a later migration is exactly how a PUBLIC
-- grant comes back (the repository has already been bitten by that once).
do $$
begin
  if exists (
    select 1 from pg_proc p join pg_namespace n on n.oid = p.pronamespace
     where n.nspname = 'public' and p.proname = 'job_unembedded_events_v1'
  ) then
    execute 'revoke all on function public.job_unembedded_events_v1(integer) from public';
    execute 'grant execute on function public.job_unembedded_events_v1(integer) to pd_embed_worker';
  end if;
  if exists (
    select 1 from pg_proc p join pg_namespace n on n.oid = p.pronamespace
     where n.nspname = 'public' and p.proname = 'job_set_event_embedding_v1'
  ) then
    execute 'revoke all on function public.job_set_event_embedding_v1(uuid, vector) from public';
    execute 'grant execute on function public.job_set_event_embedding_v1(uuid, vector) to pd_embed_worker';
  end if;
end $$;
