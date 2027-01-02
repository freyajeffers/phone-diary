-- 94 — event_embeddings.device_id scoping, anti-drift trigger, and direct HNSW search
-- pgTAP: run with `npx supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(19);

-- ---------------------------------------------------------------------------
-- 1. Schema and index presence
-- ---------------------------------------------------------------------------
select extensions.ok(
  exists (
    select 1
    from information_schema.columns
    where table_schema = 'public'
      and table_name = 'event_embeddings'
      and column_name = 'device_id'
      and data_type = 'uuid'
      and is_nullable = 'NO'
  ),
  'event_embeddings.device_id is uuid not null');

select extensions.ok(
  exists (
    select 1
    from pg_indexes
    where schemaname = 'public'
      and tablename = 'event_embeddings'
      and indexname = 'event_embeddings_device_dead_idx'
  ),
  'supporting btree index event_embeddings_device_dead_idx exists');

select extensions.ok(
  not has_function_privilege('anon', 'public.event_embeddings_sync_device_id()', 'execute')
  and not has_function_privilege('authenticated', 'public.event_embeddings_sync_device_id()', 'execute'),
  'trigger function event_embeddings_sync_device_id is not executable by API roles');

-- ---------------------------------------------------------------------------
-- Fixtures: two households / two devices to test multi-tenant isolation
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('94000000-0000-4000-8000-000000000001'),
  ('94000000-0000-4000-8000-000000000002');
insert into public.users (id, display_name) values
  ('94000000-0000-4000-8000-000000000001', 'Parent A'),
  ('94000000-0000-4000-8000-000000000002', 'Parent B');

insert into public.families (id, name, created_by, timezone) values
  ('94000000-0000-4000-8000-000000000010', 'Family A', '94000000-0000-4000-8000-000000000001', 'UTC'),
  ('94000000-0000-4000-8000-000000000020', 'Family B', '94000000-0000-4000-8000-000000000002', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('94000000-0000-4000-8000-000000000010', '94000000-0000-4000-8000-000000000001', 'owner', 'active'),
  ('94000000-0000-4000-8000-000000000020', '94000000-0000-4000-8000-000000000002', 'owner', 'active');

insert into public.devices
  (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state, created_at, timezone)
values
  ('94000000-0000-4000-8000-000000000011', '94000000-0000-4000-8000-000000000010',
   null, 'Device A', 'key-94a', 'fp-94a', 'active', now(), 'UTC'),
  ('94000000-0000-4000-8000-000000000021', '94000000-0000-4000-8000-000000000020',
   null, 'Device B', 'key-94b', 'fp-94b', 'active', now(), 'UTC');

insert into public.permission_consents
  (family_id, device_id, category, disclosure_version, enabled, source, granted_at)
values
  ('94000000-0000-4000-8000-000000000010', '94000000-0000-4000-8000-000000000011',
   'notification_text', 1, true, 'settings', now()),
  ('94000000-0000-4000-8000-000000000020', '94000000-0000-4000-8000-000000000021',
   'notification_text', 1, true, 'settings', now());

-- Device A events:
--   101: embedded via job_set_event_embedding_v1 (axis 1)
--   102: dead-lettered via job_note_embedding_failure_v1 x3 ("deadlettered volcano text")
--   103: unembedded lexical match ("unembedded dentist reminder")
--   104: expired event embedded via legacy direct INSERT (for archive offload check)
-- Device B event:
--   201: embedded via job_set_event_embedding_v1 with exact axis 1 vector (multi-tenant distractor)
insert into public.device_events
  (id, family_id, device_id, event_id, event_type, observed_at, recorded_at,
   consent_category, payload, retention_expires_at)
values
  ('94000000-0000-4000-8000-000000000101', '94000000-0000-4000-8000-000000000010',
   '94000000-0000-4000-8000-000000000011', '94000000-0000-4000-8000-000000000101',
   'NOTIFICATION_POSTED', now() - interval '1 hour', now(), 'notification_text',
   '{"package_name":"com.example.chat","label":"Chat","title":"Science","text":"solar system diorama"}',
   now() + interval '7 days'),
  ('94000000-0000-4000-8000-000000000102', '94000000-0000-4000-8000-000000000010',
   '94000000-0000-4000-8000-000000000011', '94000000-0000-4000-8000-000000000102',
   'NOTIFICATION_POSTED', now() - interval '2 hours', now(), 'notification_text',
   '{"package_name":"com.example.chat","label":"Chat","title":"Volcano","text":"deadlettered volcano text"}',
   now() + interval '7 days'),
  ('94000000-0000-4000-8000-000000000103', '94000000-0000-4000-8000-000000000010',
   '94000000-0000-4000-8000-000000000011', '94000000-0000-4000-8000-000000000103',
   'NOTIFICATION_POSTED', now() - interval '3 hours', now(), 'notification_text',
   '{"package_name":"com.example.chat","label":"Chat","title":"Dentist","text":"unembedded dentist reminder"}',
   now() + interval '7 days'),
  ('94000000-0000-4000-8000-000000000104', '94000000-0000-4000-8000-000000000010',
   '94000000-0000-4000-8000-000000000011', '94000000-0000-4000-8000-000000000104',
   'NOTIFICATION_POSTED', now() - interval '10 days', now() - interval '10 days', 'notification_text',
   '{"package_name":"com.example.chat","label":"Chat","title":"Offload","text":"expired history note"}',
   now() - interval '1 hour'),
  ('94000000-0000-4000-8000-000000000201', '94000000-0000-4000-8000-000000000020',
   '94000000-0000-4000-8000-000000000021', '94000000-0000-4000-8000-000000000201',
   'NOTIFICATION_POSTED', now() - interval '10 minutes', now(), 'notification_text',
   '{"package_name":"com.example.chat","label":"Chat","title":"OtherFamily","text":"secret other family message"}',
   now() + interval '7 days');

-- Archived event on Device A (axis 2)
insert into public.archived_device_events
  (id, family_id, device_id, event_id, event_type, schema_version, observed_at,
   recorded_at, received_at, timezone, status, source, payload, prev_hash, entry_hash,
   retention_expires_at, archived_at, embedding)
values
  ('94000000-0000-4000-8000-000000000199', '94000000-0000-4000-8000-000000000010',
   '94000000-0000-4000-8000-000000000011', '94000000-0000-4000-8000-000000000199',
   'NOTIFICATION_POSTED', 1, now() - interval '15 days', now() - interval '15 days',
   now() - interval '15 days', 'UTC', 'observed', 'test',
   '{"package_name":"com.example.chat","label":"Chat","title":"ArchivedSoccer","text":"archived soccer practice"}',
   repeat('0', 64), repeat('a', 64), now() - interval '2 days', now() - interval '1 day',
   (select array_agg(case when g = 2 then 1 else 0 end)::real[]::vector::halfvec from generate_series(1, 768) g));

-- ---------------------------------------------------------------------------
-- 2. Write paths populate device_id and enforce anti-drift trigger
-- ---------------------------------------------------------------------------
select extensions.is(
  public.job_set_event_embedding_v1(
    '94000000-0000-4000-8000-000000000101'::uuid,
    (select array_agg(case when g = 1 then 1 else 0 end)::real[]::vector from generate_series(1, 768) g),
    'nomic-embed-text'),
  true,
  'job_set_event_embedding_v1 succeeds for Device A');

select extensions.is(
  public.job_set_event_embedding_v1(
    '94000000-0000-4000-8000-000000000201'::uuid,
    (select array_agg(case when g = 1 then 1 else 0 end)::real[]::vector from generate_series(1, 768) g),
    'nomic-embed-text'),
  true,
  'job_set_event_embedding_v1 succeeds for Device B');

select extensions.is(
  (select device_id from public.event_embeddings where event_row_id = '94000000-0000-4000-8000-000000000101'),
  '94000000-0000-4000-8000-000000000011'::uuid,
  'job_set_event_embedding_v1 stores Device A device_id');

select extensions.is(
  (select device_id from public.event_embeddings where event_row_id = '94000000-0000-4000-8000-000000000201'),
  '94000000-0000-4000-8000-000000000021'::uuid,
  'job_set_event_embedding_v1 stores Device B device_id');

-- Dead-letter event 102 via 3 failures
select public.job_note_embedding_failure_v1('94000000-0000-4000-8000-000000000102'::uuid);
select public.job_note_embedding_failure_v1('94000000-0000-4000-8000-000000000102'::uuid);
select public.job_note_embedding_failure_v1('94000000-0000-4000-8000-000000000102'::uuid);

select extensions.is(
  (select device_id from public.event_embeddings where event_row_id = '94000000-0000-4000-8000-000000000102'),
  '94000000-0000-4000-8000-000000000011'::uuid,
  'job_note_embedding_failure_v1 derives and stores device_id');

-- Legacy direct insert omitting device_id gets auto-populated by trigger
insert into public.event_embeddings (event_row_id, embedding)
values (
  '94000000-0000-4000-8000-000000000104'::uuid,
  (select array_agg(case when g = 3 then 1 else 0 end)::real[]::vector::halfvec from generate_series(1, 768) g)
);

select extensions.is(
  (select device_id from public.event_embeddings where event_row_id = '94000000-0000-4000-8000-000000000104'),
  '94000000-0000-4000-8000-000000000011'::uuid,
  'trigger backfills device_id on legacy direct insert');

-- Anti-drift trigger rejects mismatched device_id on INSERT
select extensions.throws_ok(
  $$insert into public.event_embeddings (event_row_id, device_id, embedding)
    values (
      '94000000-0000-4000-8000-000000000103'::uuid,
      '94000000-0000-4000-8000-000000000021'::uuid,
      (select array_agg(case when g = 4 then 1 else 0 end)::real[]::vector::halfvec from generate_series(1, 768) g)
    )$$,
  '23514',
  null,
  'trigger rejects INSERT with wrong device_id');

-- Anti-drift trigger rejects drifting device_id on UPDATE
select extensions.throws_ok(
  $$update public.event_embeddings
       set device_id = '94000000-0000-4000-8000-000000000021'::uuid
     where event_row_id = '94000000-0000-4000-8000-000000000101'::uuid$$,
  '23514',
  null,
  'trigger rejects UPDATE that drifts device_id from parent event');

-- ---------------------------------------------------------------------------
-- 3. Archive offload cleanly moves expired event and deletes from event_embeddings
-- ---------------------------------------------------------------------------
select extensions.ok(
  (public.job_offload_expired_v1(50) ->> 'offloaded')::int >= 1,
  'archive offload moves expired event to archived_device_events');

select extensions.ok(
  not exists (
    select 1 from public.event_embeddings
    where event_row_id = '94000000-0000-4000-8000-000000000104'::uuid
  )
  and exists (
    select 1 from public.archived_device_events
    where id = '94000000-0000-4000-8000-000000000104'::uuid
      and embedding is not null
  ),
  'archive offload copies vector to archived_device_events and deletes from event_embeddings cleanly');

-- ---------------------------------------------------------------------------
-- 4. Semantic & hybrid search isolation, dead-letter exclusion, R7-05, and total parity
-- ---------------------------------------------------------------------------
grant usage on schema extensions to authenticated;
set local role authenticated;
set local request.jwt.claims = '{"sub":"94000000-0000-4000-8000-000000000001","role":"authenticated"}';

-- Semantic search on Device A with axis-1 vector:
--   - returns Device A's live embedded event (101) first
--   - returns Device A's archived embedded events (199, 104)
--   - excludes dead-lettered event (102)
--   - excludes unembedded event (103)
--   - excludes Device B's event (201) despite identical axis-1 vector
select extensions.is(
  (public.rpc_search_events_v2(
     p_device => '94000000-0000-4000-8000-000000000011',
     p_mode => 'semantic',
     p_embedding => (select array_agg(case when g = 1 then 1 else 0 end)::real[]::vector from generate_series(1, 768) g))) #>> '{results,0,title}',
  'Science',
  'semantic search ranks Device A nearest vector first and ignores Device B');

select extensions.is(
  (public.rpc_search_events_v2(
     p_device => '94000000-0000-4000-8000-000000000011',
     p_mode => 'semantic',
     p_embedding => (select array_agg(case when g = 1 then 1 else 0 end)::real[]::vector from generate_series(1, 768) g))) ->> 'total',
  '3',
  'semantic search counts only non-dead-lettered embedded rows for Device A (1 live + 2 archived)');

select extensions.ok(
  not exists (
    select 1
    from jsonb_array_elements(
      public.rpc_search_events_v2(
        p_device => '94000000-0000-4000-8000-000000000011',
        p_mode => 'semantic',
        p_embedding => (select array_agg(case when g = 1 then 1 else 0 end)::real[]::vector from generate_series(1, 768) g)) -> 'results'
    ) r
    where r ->> 'title' in ('Volcano', 'OtherFamily', 'Dentist')
  ),
  'semantic search excludes dead-lettered zero vectors, unembedded rows, and other devices');

-- Hybrid search for "volcano" (the dead-lettered row):
--   - R7-05: dead-lettered row still matches lexically with a finite score (not NaN)
select extensions.ok(
  exists (
    select 1
    from jsonb_array_elements(
      public.rpc_search_events_v2(
        p_device => '94000000-0000-4000-8000-000000000011',
        p_query => 'volcano',
        p_mode => 'hybrid',
        p_embedding => (select array_agg(case when g = 1 then 1 else 0 end)::real[]::vector from generate_series(1, 768) g)) -> 'results'
    ) r
    where r ->> 'title' = 'Volcano'
      and (r ->> 'score')::double precision > 0
      and (r ->> 'score')::double precision < 0.5
  ),
  'hybrid mode still returns dead-lettered row on lexical match with finite lexical-only score');

-- Hybrid search for "dentist" (the unembedded row):
--   - R7-05: unembedded row is unioned beside the 3 embedded rows => total = 4
select extensions.is(
  (public.rpc_search_events_v2(
     p_device => '94000000-0000-4000-8000-000000000011',
     p_query => 'dentist',
     p_mode => 'hybrid',
     p_embedding => (select array_agg(case when g = 1 then 1 else 0 end)::real[]::vector from generate_series(1, 768) g))) ->> 'total',
  '4',
  'hybrid mode preserves unembedded lexical match beside live and archived embedded rows (R7-05)');

-- Offset past the end still reports true total (single-pass count(*) over() from ranked CTE)
select extensions.is(
  (public.rpc_search_events_v2(
     p_device => '94000000-0000-4000-8000-000000000011',
     p_query => 'dentist',
     p_mode => 'hybrid',
     p_embedding => (select array_agg(case when g = 1 then 1 else 0 end)::real[]::vector from generate_series(1, 768) g),
     p_limit => 10,
     p_offset => 50)) ->> 'total',
  '4',
  'offset past end of results still returns accurate total from single-pass count(*) over()');

select * from extensions.finish();
rollback;
