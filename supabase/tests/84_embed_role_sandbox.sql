-- 84 — the embedder's role is sandboxed, proven by querying as it (R12-SC-05).
--
-- pgTAP: run with `npx supabase test db`, or in the clean room with
-- `tools/migrate/run.sh supabase/tests/84_embed_role_sandbox.sql`.
--
-- 71_embed_worker_role.sql asserts what the role may call. This file asserts what it
-- *cannot do when it is the caller*: most checks below run inside `set local role
-- pd_embed_worker`, so a bypass that came back, a table grant that reappeared, or a
-- membership someone added fails here rather than in an incident.
--
-- The fixture is a family-A device event, read by family B's parent (invisible), by
-- family A's parent (visible) and by the worker (nothing). The same row is asked about by
-- three callers in one transaction, so a pass cannot be the empty table answering every
-- question the same way.
begin;

create extension if not exists pgtap with schema extensions;

select extensions.plan(18);

-- Fixtures, created as the owner before any role switch.
insert into auth.users (id, email) values
  ('11111111-aaaa-4aaa-8aaa-111111111111', 'sandbox-a@example.test'),
  ('22222222-bbbb-4bbb-8bbb-222222222222', 'sandbox-b@example.test');

insert into public.users (id, display_name) values
  ('11111111-aaaa-4aaa-8aaa-111111111111', 'Sandbox Parent A'),
  ('22222222-bbbb-4bbb-8bbb-222222222222', 'Sandbox Parent B');

insert into public.families (id, name, created_by) values
  ('aaaaaaaa-1111-4111-8111-aaaaaaaaaaaa', 'Sandbox Family A', '11111111-aaaa-4aaa-8aaa-111111111111'),
  ('bbbbbbbb-2222-4222-8222-bbbbbbbbbbbb', 'Sandbox Family B', '22222222-bbbb-4bbb-8bbb-222222222222');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('aaaaaaaa-1111-4111-8111-aaaaaaaaaaaa', '11111111-aaaa-4aaa-8aaa-111111111111', 'owner', 'active'),
  ('bbbbbbbb-2222-4222-8222-bbbbbbbbbbbb', '22222222-bbbb-4bbb-8bbb-222222222222', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state) values
  ('dddddddd-1111-4111-8111-dddddddddddd', 'aaaaaaaa-1111-4111-8111-aaaaaaaaaaaa',
   '11111111-aaaa-4aaa-8aaa-111111111111', 'Sandbox Device A', 'sandbox-key-a', 'sandbox-fp-a', 'active');

-- Text is consent-gated at the table; the fixture grants it as a device would.
insert into public.permission_consents
  (family_id, device_id, category, disclosure_version, enabled, source, granted_at)
values ('aaaaaaaa-1111-4111-8111-aaaaaaaaaaaa', 'dddddddd-1111-4111-8111-dddddddddddd',
        'notification_text', 1, true, 'settings', now());

-- An explicit id, so the worker's job functions can be asked about this row by name.
insert into public.device_events (
  id, family_id, device_id, event_id, event_type, observed_at, recorded_at,
  consent_category, payload, retention_expires_at)
values (
  'eeeeeeee-1111-4111-8111-eeeeeeeeeeee',
  'aaaaaaaa-1111-4111-8111-aaaaaaaaaaaa',
  'dddddddd-1111-4111-8111-dddddddddddd',
  '00000000-0000-4000-8000-000000000084',
  'NOTIFICATION_POSTED',
  now(),
  now(),
  'notification_text',
  '{"package_name":"com.example.chat","label":"Chat","title":"Mum","text":"sandbox fixture text for family A"}'::jsonb,
  now() + interval '72 hours'
);

-- pgtap lives in `extensions`, which the worker cannot reach by default.
grant usage on schema extensions to pd_embed_worker;

-- 1-4. The role's attributes, read from the catalog rather than assumed from a migration.
select extensions.is(
  (select rolbypassrls from pg_roles where rolname = 'pd_embed_worker'),
  false,
  'pd_embed_worker cannot bypass row level security'
);
select extensions.is(
  (select rolsuper from pg_roles where rolname = 'pd_embed_worker'),
  false,
  'pd_embed_worker is not a superuser'
);
select extensions.is(
  (select rolcanlogin from pg_roles where rolname = 'pd_embed_worker'),
  false,
  'pd_embed_worker cannot log in'
);
select extensions.is(
  (select count(*)::int from pg_auth_members where member = 'pd_embed_worker'::regrole),
  0,
  'pd_embed_worker is a member of nothing: no SET ROLE into a wider role'
);

-- 5-6. No relation privilege and no ownership, which is what makes NOBYPASSRLS hold even
-- though the job functions are SECURITY DEFINER.
select extensions.is(
  (select count(*)::int
     from pg_class c join pg_namespace n on n.oid = c.relnamespace
    where n.nspname = 'public' and c.relkind in ('r', 'p', 'v', 'm', 'f')
      and has_table_privilege('pd_embed_worker', c.oid, 'SELECT,INSERT,UPDATE,DELETE')),
  0,
  'pd_embed_worker holds no table privilege in public'
);
select extensions.is(
  (select count(*)::int from pg_shdepend
    where refclassid = 'pg_authid'::regclass
      and refobjid = 'pd_embed_worker'::regrole and deptype = 'o'),
  0,
  'pd_embed_worker owns nothing: an owner would be exempt from its own policies'
);

set local role pd_embed_worker;

-- 7-10. As the role: it is the caller, and every door but its two functions is shut.
select extensions.is(current_user, 'pd_embed_worker', 'the caller really is pd_embed_worker');
select extensions.throws_ok(
  $$select count(*) from public.device_events$$,
  '42501', null,
  'reading device_events is denied outright'
);
select extensions.throws_ok(
  $$insert into public.event_embeddings (event_row_id, embedding)
    values ('eeeeeeee-1111-4111-8111-eeeeeeeeeeee', null)$$,
  '42501', null,
  'writing event_embeddings directly is denied: the vector goes through the job function'
);
select extensions.throws_ok(
  $$create table public.sandbox_created (id int)$$,
  '42501', null,
  'it cannot create a table, so it can never own one'
);

reset role;

-- 11-13. The policy, with a SELECT grant added on purpose: even then the worker is not
-- admitted by any policy (they are written for `authenticated`), while the same JWT
-- claims as a parent do admit the row. This is the RLS layer, separated from the grant
-- layer above.
-- 11-12. The policy layer, separated from the grant layer above. `authenticated` holds no
-- SELECT on device_events at all (the Class-D revoke), so the policy is demonstrated on a
-- fixture table that carries the same predicate device_events_read uses. The worker gets
-- an explicit SELECT grant and the same JWT claims a parent has; the policy still names
-- only `authenticated`, so nothing is admitted to it.
create table public.sandbox_policy_fixture (family_id uuid, note text);
insert into public.sandbox_policy_fixture values
  ('aaaaaaaa-1111-4111-8111-aaaaaaaaaaaa', 'family A'),
  ('bbbbbbbb-2222-4222-8222-bbbbbbbbbbbb', 'family B');
alter table public.sandbox_policy_fixture enable row level security;
create policy sandbox_policy_fixture_read on public.sandbox_policy_fixture
  for select to authenticated
  using (has_family_role(family_id, array['owner', 'parent']));
grant select on public.sandbox_policy_fixture to authenticated, pd_embed_worker;

set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-aaaa-4aaa-8aaa-111111111111","role":"authenticated"}';
select extensions.is(
  (select count(*)::int from public.sandbox_policy_fixture),
  1,
  'family A''s parent sees its own family row through the policy'
);
set local request.jwt.claims = '{"sub":"22222222-bbbb-4bbb-8bbb-222222222222","role":"authenticated"}';
select extensions.is(
  (select count(*)::int from public.sandbox_policy_fixture),
  1,
  'family B''s parent sees only family B: the policy excludes the other row'
);
reset role;

set local role pd_embed_worker;
set local request.jwt.claims = '{"sub":"11111111-aaaa-4aaa-8aaa-111111111111","role":"authenticated"}';
select extensions.is(
  (select count(*)::int from public.sandbox_policy_fixture),
  0,
  'granted SELECT and a parent''s claims, pd_embed_worker still sees no row: no policy admits it'
);
reset role;

-- 14-16. The worker's actual job: it can list the queue and write the vector through the
-- two functions, and the row it wrote is really there.
set local role pd_embed_worker;
select extensions.is(
  (select count(*)::int
     from jsonb_array_elements(public.job_unembedded_events_v1(200)) e
    where e->>'event_row_id' = 'eeeeeeee-1111-4111-8111-eeeeeeeeeeee'),
  1,
  'the job function lists the unembedded fixture row'
);
select extensions.ok(
  public.job_set_event_embedding_v1(
    'eeeeeeee-1111-4111-8111-eeeeeeeeeeee',
    (select ('[' || string_agg('0.5', ',') || ']')::vector from generate_series(1, 768))
  ),
  'the job function writes the vector'
);
reset role;
select extensions.is(
  (select count(*)::int from public.event_embeddings
    where event_row_id = 'eeeeeeee-1111-4111-8111-eeeeeeeeeeee'),
  1,
  'the vector is stored against the event row'
);

-- 17-18. "Even on tables it owns": an owner is exempt from its own policies unless the
-- table is forced, which is why the worker is allowed to own nothing. Both halves are
-- shown, on a table it owns, in this transaction only.
create table public.sandbox_owned (id int);
insert into public.sandbox_owned values (1);
alter table public.sandbox_owned enable row level security;
create policy sandbox_owned_read on public.sandbox_owned for select to authenticated using (true);
-- Postgres refuses to hand a table to a role that cannot CREATE in the schema, which is
-- itself part of the answer: the worker could not own a table in `public` even if the
-- migration said nothing. The ownership is set up here by granting that one bit for the
-- length of the transaction, then taken away again.
grant create on schema public to pd_embed_worker;
alter table public.sandbox_owned owner to pd_embed_worker;
revoke create on schema public from pd_embed_worker;

set local role pd_embed_worker;
select extensions.is(
  (select count(*)::int from public.sandbox_owned),
  1,
  'an owner sees through its own policy when RLS is not forced'
);
alter table public.sandbox_owned force row level security;
select extensions.is(
  (select count(*)::int from public.sandbox_owned),
  0,
  'with FORCE, the policy applies to the owner too'
);
reset role;

select * from extensions.finish();
rollback;
