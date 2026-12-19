-- 22 — semantic and hybrid search, proven without an embedding model
--
-- Synthetic vectors: the point of this test is the ranking and the guarding, not
-- the model. That keeps it fast, deterministic, and runnable in CI where no model
-- is available.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(10);

insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('33333333-3333-3333-3333-333333333333');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent'),
  ('33333333-3333-3333-3333-333333333333', 'Device user');

insert into public.families (id, name, created_by)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Semantic Family', '11111111-1111-1111-1111-111111111111');

insert into public.family_memberships (family_id, user_id, role, status)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-0000-0000-0000-0000000000c1', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Semantic Device', 'k', 'fp-sem', 'active');

-- Text is consent-gated at the table; the fixture grants it as a device would.
insert into public.permission_consents
  (family_id, device_id, category, disclosure_version, enabled, source, granted_at)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'dddddddd-0000-0000-0000-0000000000c1', 'notification_text', 1, true, 'settings', now());

insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  consent_category, payload, retention_expires_at)
values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000c1',
   '00000000-0000-0000-0000-00000000000a','NOTIFICATION_POSTED', now() - interval '1 hour', now(),
   'notification_text', '{"package_name":"com.example.chat","label":"Chat","title":"Mum","text":"homework is due tomorrow"}',
   now() + interval '72 hours'),
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000c1',
   '00000000-0000-0000-0000-00000000000b','NOTIFICATION_POSTED', now() - interval '2 hours', now(),
   'notification_text', '{"package_name":"com.example.shop","label":"Shop","title":"Parcel","text":"your parcel arrives tuesday"}',
   now() + interval '72 hours'),
  -- No vector: the embedding pass has not reached this one.
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','dddddddd-0000-0000-0000-0000000000c1',
   '00000000-0000-0000-0000-00000000000c','NOTIFICATION_POSTED', now() - interval '3 hours', now(),
   'notification_text', '{"package_name":"com.example.chat","label":"Chat","title":"Mum","text":"dentist appointment"}',
   now() + interval '72 hours');

-- Two unit vectors, so cosine distance is exact and obvious. They go in the
-- derived table: device_events is append-only and refuses updates by design.
insert into public.event_embeddings (event_row_id, embedding)
select e.id,
       (select ('[' || string_agg(case when g = v.axis then '1' else '0' end, ',') || ']')::vector
        from generate_series(1, 768) g)
from (values ('00000000-0000-0000-0000-00000000000a'::uuid, 1),
             ('00000000-0000-0000-0000-00000000000b'::uuid, 2)) as v(event_id, axis)
join public.device_events e on e.event_id = v.event_id;

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

-- The query vector is the parcel one.
select extensions.is(
  (public.rpc_search_events_v2(
     p_device => 'dddddddd-0000-0000-0000-0000000000c1',
     p_mode => 'semantic',
     p_embedding => (select ('[' || string_agg(case when g = 2 then '1' else '0' end, ',') || ']')::vector
                     from generate_series(1, 768) g))) #>> '{results,0,title}',
  'Parcel',
  'semantic search ranks the nearest vector first');

select extensions.is(
  (public.rpc_search_events_v2(
     p_device => 'dddddddd-0000-0000-0000-0000000000c1',
     p_mode => 'semantic',
     p_embedding => (select ('[' || string_agg(case when g = 2 then '1' else '0' end, ',') || ']')::vector
                     from generate_series(1, 768) g))) ->> 'total',
  '2',
  'an event without a vector is excluded rather than ranked at the bottom');

select extensions.ok(
  ((public.rpc_search_events_v2(
      p_device => 'dddddddd-0000-0000-0000-0000000000c1',
      p_mode => 'semantic',
      p_embedding => (select ('[' || string_agg(case when g = 2 then '1' else '0' end, ',') || ']')::vector
                      from generate_series(1, 768) g))) #>> '{results,1,title}')::text = 'Mum',
  'the weaker match is still returned, ranked second');

-- The regression that mattered: "school assignment" appears in no event, and
-- semantic search must still return the homework one.
select extensions.is(
  (public.rpc_search_events_v2(
     p_device => 'dddddddd-0000-0000-0000-0000000000c1',
     p_query => 'school assignment',
     p_mode => 'semantic',
     p_embedding => (select ('[' || string_agg(case when g = 1 then '1' else '0' end, ',') || ']')::vector
                     from generate_series(1, 768) g))) #>> '{results,0,title}',
  'Mum',
  'semantic ignores whether the words appear, which is the whole point');

select extensions.is(
  (public.rpc_search_events_v2(
     p_device => 'dddddddd-0000-0000-0000-0000000000c1',
     p_query => 'homework',
     p_mode => 'hybrid',
     p_embedding => (select ('[' || string_agg(case when g = 2 then '1' else '0' end, ',') || ']')::vector
                     from generate_series(1, 768) g))) #>> '{results,1,title}',
  'Mum',
  'hybrid keeps the word match beside the nearest vector instead of replacing either');

-- The regression that mattered: "school assignment" appears in no event, and
-- semantic search must still return the homework one.
select extensions.is(
  (public.rpc_search_events_v2(
     p_device => 'dddddddd-0000-0000-0000-0000000000c1',
     p_query => 'school assignment',
     p_mode => 'semantic',
     p_embedding => (select ('[' || string_agg(case when g = 1 then '1' else '0' end, ',') || ']')::vector
                     from generate_series(1, 768) g))) #>> '{results,0,title}',
  'Mum',
  'semantic ignores whether the words appear, which is the whole point');

select extensions.is(
  (public.rpc_search_events_v2(
     p_device => 'dddddddd-0000-0000-0000-0000000000c1',
     p_query => 'homework',
     p_mode => 'hybrid',
     p_embedding => (select ('[' || string_agg(case when g = 2 then '1' else '0' end, ',') || ']')::vector
                     from generate_series(1, 768) g))) ->> 'total',
  '2',
  'hybrid unions the lexical match and the embedded rows, and counts what it returns');

-- R7-05: a lexical match without a vector still comes back in hybrid mode, so a missing
-- or tampered embedding table cannot make an event vanish from search.
select extensions.is(
  (public.rpc_search_events_v2(
     p_device => 'dddddddd-0000-0000-0000-0000000000c1',
     p_query => 'dentist',
     p_mode => 'hybrid',
     p_embedding => (select ('[' || string_agg(case when g = 2 then '1' else '0' end, ',') || ']')::vector
                     from generate_series(1, 768) g))) ->> 'total',
  '3',
  'hybrid keeps a word-matching row whose embedding is absent, beside embedded rows');

select extensions.throws_ok(
  $$select public.rpc_search_events_v2(
      p_device => 'dddddddd-0000-0000-0000-0000000000c1', p_mode => 'semantic')$$,
  'PT400',
  null,
  'a semantic search without a vector is refused, not silently empty');

reset role;

-- Scoped to this fixture: the job is global, so a lived-in database legitimately
-- has other rows waiting. Counting them all would make this test depend on
-- whatever else ran on the machine.
select extensions.is(
  (select count(*)
   from jsonb_array_elements(public.job_unembedded_events_v1(200)) e
   where e ->> 'device_id' = 'dddddddd-0000-0000-0000-0000000000c1'),
  1::bigint,
  'the embedding pass is told exactly which events still need a vector');

select * from extensions.finish();

rollback;
