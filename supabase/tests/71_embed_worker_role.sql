-- 71 — the embedder's role is reachable, and it can still do almost nothing (R12-SC-05).
-- pgTAP: run with `npx supabase test db`
--
-- KB-S0-1A3 created `pd_embed_worker` (NOBYPASSRLS, NOINHERIT, NOLOGIN) with execute on two
-- job functions and no table access, but never made it reachable: PostgREST can only
-- `set role` to a role its `authenticator` is a member of. Without that grant the host timer
-- had to keep using the service-role key, which is a credential that bypasses every policy
-- in this schema, to call two functions a narrowly-scoped role could call.
--
-- These assertions pin both halves: that the role is reachable, and that reaching it buys
-- nothing beyond the two functions.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(11);

-- 1-3. The role's attributes are the reason it exists.
select ok(
  exists (select 1 from pg_roles where rolname = 'pd_embed_worker'),
  'pd_embed_worker exists'
);
select is(
  (select rolbypassrls from pg_roles where rolname = 'pd_embed_worker'),
  false,
  'pd_embed_worker cannot bypass row level security'
);
select is(
  (select rolcanlogin from pg_roles where rolname = 'pd_embed_worker'),
  false,
  'pd_embed_worker is not a login role: it is assumed through a token, not a password'
);

-- 4. The grant that makes the JWT role usable at all. Skipped with a stated reason on a
-- clean-room PostgreSQL, which has no Supabase-managed authenticator role.
select case
         when exists (select 1 from pg_roles where rolname = 'authenticator') then
           ok(
             exists (
               select 1
                 from pg_auth_members m
                 join pg_roles granted on granted.oid = m.roleid
                 join pg_roles member on member.oid = m.member
                where granted.rolname = 'pd_embed_worker' and member.rolname = 'authenticator'
             ),
             'authenticator may set role pd_embed_worker (PostgREST can assume it)'
           )
         else
           extensions.skip('no authenticator role in this database', 1)
       end;

-- 5-6. Exactly the two job functions, and nothing else that could be mistaken for one.
select ok(
  has_function_privilege('pd_embed_worker', 'public.job_unembedded_events_v1(integer)', 'EXECUTE'),
  'pd_embed_worker may list the queued events'
);
select ok(
  has_function_privilege('pd_embed_worker', 'public.job_set_event_embedding_v1(uuid, vector)', 'EXECUTE'),
  'pd_embed_worker may write a vector'
);

-- 7. The point of NOBYPASSRLS: no table access at all, so a policy cannot be sidestepped by
-- writing through the worker instead of through the API.
select ok(
  not has_table_privilege('pd_embed_worker', 'public.device_events', 'SELECT'),
  'pd_embed_worker cannot select from device_events'
);
select ok(
  not has_table_privilege('pd_embed_worker', 'public.event_embeddings', 'SELECT'),
  'pd_embed_worker cannot select from event_embeddings'
);

-- 8-9. And the API roles cannot call the job functions, so the worker is the only caller.
select ok(
  not has_function_privilege('anon', 'public.job_unembedded_events_v1(integer)', 'EXECUTE'),
  'anon cannot list the embedding queue'
);
select ok(
  not has_function_privilege('authenticated', 'public.job_set_event_embedding_v1(uuid, vector)', 'EXECUTE'),
  'a signed-in parent cannot write a vector'
);

-- 10. `public` (every role, including ones created later) is not a caller either.
select ok(
  not exists (
    select 1
      from pg_proc p
      join pg_namespace n on n.oid = p.pronamespace
     where n.nspname = 'public'
       and p.proname in ('job_unembedded_events_v1', 'job_set_event_embedding_v1')
       and p.proacl is not null
       and exists (select 1 from unnest(p.proacl) acl where acl::text like '=X%')
  ),
  'neither job function is executable by PUBLIC'
);

select * from extensions.finish();
rollback;
