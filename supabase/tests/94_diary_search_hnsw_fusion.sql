-- 94 — direct HNSW + GIN candidate fusion in rpc_search_events_v2
-- pgTAP: run with `npx supabase test db`
--
-- Covers:
--   1. Live + archived hybrid search ranking and deduplication
--   2. Unembedded lexical matches (live and archived) preserved in hybrid mode (R7-05)
--   3. p_types and p_has_snapshot filters in hybrid and semantic modes
--   4. Pagination (p_limit + p_offset, including offset >= total) and total >= rows
--   5. Cross-family authorization refusal (PT404) and missing embedding refusal (PT400)
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(14);

-- ---------------------------------------------------------------------------
-- Fixtures: two households, one active device with live + archived events
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('94000000-0000-4000-8000-000000000001'),
  ('94000000-0000-4000-8000-000000000002'),
  ('94000000-0000-4000-8000-000000000003');

insert into public.users (id, display_name) values
  ('94000000-0000-4000-8000-000000000001', 'Fusion Parent'),
  ('94000000-0000-4000-8000-000000000002', 'Other Family Parent'),
  ('94000000-0000-4000-8000-000000000003', 'Fusion Child');

insert into public.families (id, name, created_by, timezone) values
  ('94000000-0000-4000-8000-000000000010', 'Fusion Family', '94000000-0000-4000-8000-000000000001', 'UTC'),
  ('94000000-0000-4000-8000-000000000020', 'Intruder Family', '94000000-0000-4000-8000-000000000002', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('94000000-0000-4000-8000-000000000010', '94000000-0000-4000-8000-000000000001', 'owner', 'active'),
  ('94000000-0000-4000-8000-000000000020', '94000000-0000-4000-8000-000000000002', 'owner', 'active');

insert into public.devices (
  id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state, timezone
) values (
  '94000000-0000-4000-8000-000000000011',
  '94000000-0000-4000-8000-000000000010',
  '94000000-0000-4000-8000-000000000003',
  'Fusion Phone', 'k-94', 'fp-94', 'active', 'UTC'
);

insert into public.permission_consents (
  family_id, device_id, category, disclosure_version, enabled, source, granted_at
) values
  ('94000000-0000-4000-8000-000000000010', '94000000-0000-4000-8000-000000000011', 'notification_text', 1, true, 'settings', now()),
  ('94000000-0000-4000-8000-000000000010', '94000000-0000-4000-8000-000000000011', 'screen_text', 1, true, 'settings', now());

-- Live events:
--   101: NOTIFICATION_POSTED, embedded (axis 1), text mentions volcano
--   102: SCREEN_TEXT, embedded (axis 2), live snapshot, text mentions robotics
--   103: SCREEN_TEXT, embedded (axis 3), expired snapshot, text mentions robotics
--   104: NOTIFICATION_POSTED, NO embedding, text mentions telescope (R7-05 live lexical)
insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  consent_category, payload, retention_expires_at
) values
  ('94000000-0000-4000-8000-000000000010', '94000000-0000-4000-8000-000000000011',
   '94000000-0000-4000-8000-000000000101', 'NOTIFICATION_POSTED',
   '2026-12-20T10:00:00Z', now(), 'notification_text',
   '{"package_name":"com.example.chat","label":"Chat","title":"Live Volcano","text":"volcano project poster"}',
   now() + interval '7 days'),
  ('94000000-0000-4000-8000-000000000010', '94000000-0000-4000-8000-000000000011',
   '94000000-0000-4000-8000-000000000102', 'SCREEN_TEXT',
   '2026-12-20T11:00:00Z', now(), 'screen_text',
   '{"package_name":"com.example.browser","label":"Browser","title":"Live Snap","text":"robotics club schedule"}',
   now() + interval '7 days'),
  ('94000000-0000-4000-8000-000000000010', '94000000-0000-4000-8000-000000000011',
   '94000000-0000-4000-8000-000000000103', 'SCREEN_TEXT',
   '2026-12-20T12:00:00Z', now(), 'screen_text',
   '{"package_name":"com.example.browser","label":"Browser","title":"Expired Snap","text":"robotics club notes"}',
   now() + interval '7 days'),
  ('94000000-0000-4000-8000-000000000010', '94000000-0000-4000-8000-000000000011',
   '94000000-0000-4000-8000-000000000104', 'NOTIFICATION_POSTED',
   '2026-12-20T13:00:00Z', now(), 'notification_text',
   '{"package_name":"com.example.chat","label":"Chat","title":"Unembedded Live","text":"telescope stargazing tonight"}',
   now() + interval '7 days');

insert into public.event_embeddings (event_row_id, embedding)
select e.id,
       (select ('[' || string_agg(case when g = v.axis then '1' else '0' end, ',') || ']')::vector::halfvec
        from generate_series(1, 768) g)
from (values
  ('94000000-0000-4000-8000-000000000101'::uuid, 1),
  ('94000000-0000-4000-8000-000000000102'::uuid, 2),
  ('94000000-0000-4000-8000-000000000103'::uuid, 3)
) as v(event_id, axis)
join public.device_events e on e.event_id = v.event_id;

-- Archived events:
--   201: NOTIFICATION_POSTED, embedded (axis 4), text mentions volcano
--   202: NOTIFICATION_POSTED, NO embedding, text mentions telescope (R7-05 archived lexical)
--   203: CALL_LOG, embedded (axis 5)
insert into public.archived_device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  payload, prev_hash, entry_hash, retention_expires_at, embedding
) values
  ('94000000-0000-4000-8000-000000000010', '94000000-0000-4000-8000-000000000011',
   '94000000-0000-4000-8000-000000000201', 'NOTIFICATION_POSTED',
   '2026-12-10T10:00:00Z', now() - interval '10 days',
   '{"package_name":"com.example.chat","label":"Chat","title":"Archived Volcano","text":"volcano experiment notes"}',
   'genesis', 'arch-hash-201', now() - interval '2 days',
   (select ('[' || string_agg(case when g = 4 then '1' else '0' end, ',') || ']')::vector::halfvec
    from generate_series(1, 768) g)),
  ('94000000-0000-4000-8000-000000000010', '94000000-0000-4000-8000-000000000011',
   '94000000-0000-4000-8000-000000000202', 'NOTIFICATION_POSTED',
   '2026-12-10T11:00:00Z', now() - interval '10 days',
   '{"package_name":"com.example.chat","label":"Chat","title":"Unembedded Archived","text":"telescope lens cleaning"}',
   'arch-hash-201', 'arch-hash-202', now() - interval '2 days',
   null),
  ('94000000-0000-4000-8000-000000000010', '94000000-0000-4000-8000-000000000011',
   '94000000-0000-4000-8000-000000000203', 'CALL_LOG',
   '2026-12-10T12:00:00Z', now() - interval '10 days',
   '{"call_type":"incoming","duration_seconds":90,"title":"Archived Call"}',
   'arch-hash-202', 'arch-hash-203', now() - interval '2 days',
   (select ('[' || string_agg(case when g = 5 then '1' else '0' end, ',') || ']')::vector::halfvec
    from generate_series(1, 768) g));

-- Live snapshot on 102, expired snapshot on 103.
insert into public.screen_snapshots (
  family_id, device_id, event_id, observed_at, received_at, snapshot, expires_at
) values
  ('94000000-0000-4000-8000-000000000010', '94000000-0000-4000-8000-000000000011',
   '94000000-0000-4000-8000-000000000102', '2026-12-20T11:00:00Z', now(),
   '{"v":"pd.screen_snapshot.v1","root":{}}'::jsonb, now() + interval '48 hours'),
  ('94000000-0000-4000-8000-000000000010', '94000000-0000-4000-8000-000000000011',
   '94000000-0000-4000-8000-000000000103', '2026-12-20T12:00:00Z', now() - interval '8 days',
   '{"v":"pd.screen_snapshot.v1","root":{}}'::jsonb, now() - interval '1 day');

grant usage on schema extensions to authenticated;

set local role authenticated;
set local request.jwt.claims = '{"sub":"94000000-0000-4000-8000-000000000001","role":"authenticated"}';

-- ---------------------------------------------------------------------------
-- 1. Live + archived hybrid search ranking and deduplication
-- ---------------------------------------------------------------------------
-- Query along axis 4 (Archived Volcano) with text "volcano":
--   5 embedded rows (3 live + 2 archived) match; Archived Volcano is rank 0,
--   Live Volcano is rank 1, and neither is duplicated despite matching both vec and lex.
select extensions.is(
  (public.rpc_search_events_v2(
     p_device => '94000000-0000-4000-8000-000000000011',
     p_query => 'volcano',
     p_mode => 'hybrid',
     p_embedding => (select ('[' || string_agg(case when g = 4 then '1' else '0' end, ',') || ']')::vector
                     from generate_series(1, 768) g))) #>> '{results,0,title}',
  'Archived Volcano',
  'hybrid ranks matching archived event first when its vector and text both match');

select extensions.is(
  (public.rpc_search_events_v2(
     p_device => '94000000-0000-4000-8000-000000000011',
     p_query => 'volcano',
     p_mode => 'hybrid',
     p_embedding => (select ('[' || string_agg(case when g = 4 then '1' else '0' end, ',') || ']')::vector
                     from generate_series(1, 768) g))) ->> 'total',
  '5',
  'hybrid deduplicates rows found by both vector and lexical branches (5 embedded rows total)');

-- ---------------------------------------------------------------------------
-- 2. Unembedded lexical matches (R7-05) across live and archived tables
-- ---------------------------------------------------------------------------
-- Query for "telescope" (matches unembedded live 104 + unembedded archived 202)
-- alongside the 5 embedded rows => 7 distinct rows total.
select extensions.is(
  (public.rpc_search_events_v2(
     p_device => '94000000-0000-4000-8000-000000000011',
     p_query => 'telescope',
     p_mode => 'hybrid',
     p_embedding => (select ('[' || string_agg(case when g = 1 then '1' else '0' end, ',') || ']')::vector
                     from generate_series(1, 768) g))) ->> 'total',
  '7',
  'hybrid unions unembedded live and archived lexical matches alongside embedded rows');

select extensions.ok(
  exists (
    select 1
    from jsonb_array_elements(
      (public.rpc_search_events_v2(
         p_device => '94000000-0000-4000-8000-000000000011',
         p_query => 'telescope',
         p_mode => 'hybrid',
         p_embedding => (select ('[' || string_agg(case when g = 1 then '1' else '0' end, ',') || ']')::vector
                         from generate_series(1, 768) g))) -> 'results') r
    where r ->> 'event_id' = '94000000-0000-4000-8000-000000000104'
  ),
  'unembedded live lexical match appears in hybrid results');

select extensions.ok(
  exists (
    select 1
    from jsonb_array_elements(
      (public.rpc_search_events_v2(
         p_device => '94000000-0000-4000-8000-000000000011',
         p_query => 'telescope',
         p_mode => 'hybrid',
         p_embedding => (select ('[' || string_agg(case when g = 1 then '1' else '0' end, ',') || ']')::vector
                         from generate_series(1, 768) g))) -> 'results') r
    where r ->> 'event_id' = '94000000-0000-4000-8000-000000000202'
  ),
  'unembedded archived lexical match appears in hybrid results');

-- ---------------------------------------------------------------------------
-- 3. p_types and p_has_snapshot filters in hybrid and semantic modes
-- ---------------------------------------------------------------------------
select extensions.is(
  (public.rpc_search_events_v2(
     p_device => '94000000-0000-4000-8000-000000000011',
     p_query => 'robotics',
     p_mode => 'hybrid',
     p_types => array['SCREEN_TEXT'],
     p_has_snapshot => true,
     p_embedding => (select ('[' || string_agg(case when g = 2 then '1' else '0' end, ',') || ']')::vector
                     from generate_series(1, 768) g))) ->> 'total',
  '1',
  'hybrid with p_types=SCREEN_TEXT and p_has_snapshot=true returns only the live snapshot row');

select extensions.is(
  (public.rpc_search_events_v2(
     p_device => '94000000-0000-4000-8000-000000000011',
     p_query => 'robotics',
     p_mode => 'hybrid',
     p_types => array['SCREEN_TEXT'],
     p_has_snapshot => false,
     p_embedding => (select ('[' || string_agg(case when g = 3 then '1' else '0' end, ',') || ']')::vector
                     from generate_series(1, 768) g))) ->> 'total',
  '1',
  'hybrid with p_types=SCREEN_TEXT and p_has_snapshot=false matches the expired snapshot row');

select extensions.is(
  (public.rpc_search_events_v2(
     p_device => '94000000-0000-4000-8000-000000000011',
     p_mode => 'semantic',
     p_types => array['CALL_LOG'],
     p_embedding => (select ('[' || string_agg(case when g = 5 then '1' else '0' end, ',') || ']')::vector
                     from generate_series(1, 768) g))) #>> '{results,0,title}',
  'Archived Call',
  'semantic search with p_types=CALL_LOG finds the archived embedded call');

-- ---------------------------------------------------------------------------
-- 4. Pagination and total >= rows invariant (including offset >= total)
-- ---------------------------------------------------------------------------
select extensions.ok(
  (select ((res ->> 'total')::int = 5)
          and (jsonb_array_length(res -> 'results') = 2)
          and ((res ->> 'total')::int >= jsonb_array_length(res -> 'results'))
   from (
     select public.rpc_search_events_v2(
       p_device => '94000000-0000-4000-8000-000000000011',
       p_query => 'volcano',
       p_mode => 'hybrid',
       p_embedding => (select ('[' || string_agg(case when g = 4 then '1' else '0' end, ',') || ']')::vector
                       from generate_series(1, 768) g),
       p_limit => 2,
       p_offset => 2) as res
   ) q),
  'paginated hybrid search returns page 2 with total=5 and total >= rows');

select extensions.ok(
  (select ((res ->> 'total')::int = 5)
          and (jsonb_array_length(res -> 'results') = 0)
   from (
     select public.rpc_search_events_v2(
       p_device => '94000000-0000-4000-8000-000000000011',
       p_query => 'volcano',
       p_mode => 'hybrid',
       p_embedding => (select ('[' || string_agg(case when g = 4 then '1' else '0' end, ',') || ']')::vector
                       from generate_series(1, 768) g),
       p_limit => 2,
       p_offset => 50) as res
   ) q),
  'hybrid search past the last page still reports total=5 with empty results');

-- ---------------------------------------------------------------------------
-- 5. Validation, authorization, and view guardrails
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$select public.rpc_search_events_v2(
      p_device => '94000000-0000-4000-8000-000000000011',
      p_query => 'volcano',
      p_mode => 'hybrid')$$,
  'PT400',
  null,
  'hybrid mode without p_embedding is rejected with PT400');

set local request.jwt.claims = '{"sub":"94000000-0000-4000-8000-000000000002","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_search_events_v2(
      p_device => '94000000-0000-4000-8000-000000000011',
      p_query => 'volcano',
      p_mode => 'hybrid',
      p_embedding => (select ('[' || string_agg(case when g = 1 then '1' else '0' end, ',') || ']')::vector
                      from generate_series(1, 768) g))$$,
  'PT404',
  null,
  'another family is refused hybrid search with PT404');

reset role;

select extensions.ok(
  exists (
    select 1
    from pg_class c
    join pg_namespace n on n.oid = c.relnamespace
    where n.nspname = 'public'
      and c.relname = 'all_device_events'
      and c.reloptions @> array['security_invoker=true', 'security_barrier=true']
  ),
  'public.all_device_events retains security_invoker and security_barrier options');

select extensions.is(
  (select count(*)::int
   from pg_indexes
   where schemaname = 'public'
     and tablename = 'event_embeddings'),
  2,
  'public.event_embeddings has no added indexes beyond pkey and HNSW');

select * from extensions.finish();
rollback;
