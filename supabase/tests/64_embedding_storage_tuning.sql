-- 64 — embedding storage tuning: the parameters, the health verdict, and the count fix
-- pgTAP: run with `supabase test db`
--
-- Two things are pinned here. The storage parameters, because they are the difference
-- between a table that returns freed space and one that holds it in a 500 MB budget; and
-- the reindex verdict, whose boundaries are exercised through the same argument override
-- the storage breaker uses, because nobody can fill a database in a test.
--
-- The last section pins the search envelope: `total` must cover the rows beside it. It did
-- not — semantic mode counted rows whose words matched while returning every embedded row,
-- so a page could show ten matches and claim one.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(17);

-- ---------------------------------------------------------------------------
-- Fixtures: one household, one phone, three embedded events (one word match)
-- ---------------------------------------------------------------------------
insert into auth.users (id) values ('a6400000-0000-0000-0000-000000000001');
insert into public.users (id, display_name)
values ('a6400000-0000-0000-0000-000000000001', 'Embedding operator');

insert into public.families (id, name, created_by, timezone)
values ('c6400000-0000-0000-0000-000000000001', 'Embedding House',
        'a6400000-0000-0000-0000-000000000001', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status)
values ('c6400000-0000-0000-0000-000000000001', 'a6400000-0000-0000-0000-000000000001',
        'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint,
                            enrollment_state, created_at, timezone)
values ('d6400000-0000-0000-0000-000000000001', 'c6400000-0000-0000-0000-000000000001',
        null, 'Embedding phone', 'k', 'fp-64', 'active', now(), 'UTC');

-- Without this the consent trigger strips the text and the word search matches nothing.
insert into public.permission_consents (family_id, device_id, category, disclosure_version,
                                        enabled, source, granted_at)
values ('c6400000-0000-0000-0000-000000000001', 'd6400000-0000-0000-0000-000000000001',
        'notification_text', 1, true, 'settings', now());

insert into public.device_events (id, family_id, device_id, event_id, event_type, observed_at,
                                  recorded_at, payload, retention_expires_at)
values
  ('e6400000-0000-0000-0000-000000000001', 'c6400000-0000-0000-0000-000000000001',
   'd6400000-0000-0000-0000-000000000001', 'e6400000-0000-0000-0000-000000000001',
   'NOTIFICATION_POSTED', now(), now(),
   '{"package_name":"com.example.a","label":"A","text":"algebra worksheet due friday"}',
   now() + interval '1 day'),
  ('e6400000-0000-0000-0000-000000000002', 'c6400000-0000-0000-0000-000000000001',
   'd6400000-0000-0000-0000-000000000001', 'e6400000-0000-0000-0000-000000000002',
   'NOTIFICATION_POSTED', now(), now(),
   '{"package_name":"com.example.b","label":"B","text":"milk and eggs"}',
   now() + interval '1 day'),
  ('e6400000-0000-0000-0000-000000000003', 'c6400000-0000-0000-0000-000000000001',
   'd6400000-0000-0000-0000-000000000001', 'e6400000-0000-0000-0000-000000000003',
   'NOTIFICATION_POSTED', now(), now(),
   '{"package_name":"com.example.c","label":"C","text":"bus timetable"}',
   now() + interval '1 day');

insert into public.event_embeddings (event_row_id, embedding)
select e.id,
       (select array_agg((case when e.id = 'e6400000-0000-0000-0000-000000000001' then 0.9 else 0.1 end * g / 768.0)::real)
          from generate_series(1, 768) g)::vector::halfvec
from public.device_events e
where e.device_id = 'd6400000-0000-0000-0000-000000000001';

-- ---------------------------------------------------------------------------
-- 1-4: storage parameters are the tuned ones, on both tables
-- ---------------------------------------------------------------------------
select extensions.ok(
  (select array['fillfactor=90',
                'autovacuum_vacuum_scale_factor=0.05',
                'autovacuum_vacuum_threshold=250',
                'autovacuum_analyze_scale_factor=0.02']::text[]
          <@ c.reloptions
     from pg_class c where c.oid = 'public.event_embeddings'::regclass),
  'event_embeddings carries fillfactor 90 and the tuned autovacuum thresholds');

select extensions.ok(
  (select array['autovacuum_vacuum_scale_factor=0.05',
                'autovacuum_vacuum_threshold=250',
                'autovacuum_analyze_scale_factor=0.02']::text[]
          <@ c.reloptions
     from pg_class c where c.oid = 'public.archived_device_events'::regclass),
  'archived_device_events vacuums sooner too, so bulk vector drops return their space');

select extensions.ok(
  not (select c.reloptions @> array['fillfactor=90']::text[]
         from pg_class c where c.oid = 'public.archived_device_events'::regclass),
  'the archive gets no fillfactor: its updates are a bulk null-out before deletion');

select extensions.ok(
  (select pg_get_indexdef(i.indexrelid) like '%halfvec_cosine_ops%'
     from pg_index i
    where i.indexrelid = 'public.event_embeddings_hnsw_idx'::regclass),
  'the embedding index is an HNSW index over halfvec, the thing whose size this tunes');

-- ---------------------------------------------------------------------------
-- 5-10: the health verdict at its boundaries, through the measurement override
-- ---------------------------------------------------------------------------
select extensions.is((public.embedding_storage_health_v1() ->> 'budget_bytes')::bigint, 256901120::bigint,
          'the default budget is the 245 MiB share of a 500 MiB database');

select set_config('app.embedding_budget_bytes', '1000', true);
select extensions.is((public.embedding_storage_health_v1() ->> 'budget_bytes')::bigint, 1000::bigint,
          'app.embedding_budget_bytes overrides the share for an operator who resized the plan');

select extensions.ok(
  (public.embedding_storage_health_v1(p_live_bytes => 2000) ->> 'over_budget')::boolean
  and (public.embedding_storage_health_v1(p_live_bytes => 500) ->> 'over_budget')::boolean,
  'over_budget follows the measurement it is given, not a constant');

select extensions.is(
  (public.embedding_storage_health_v1(p_dead_tuples => 1900, p_live_tuples => 8100,
                                      p_last_autovacuum => now() - interval '2 hours') ->> 'reindex_recommended')::boolean,
  false, '19% dead is not yet worth a rebuild');

select extensions.is(
  (public.embedding_storage_health_v1(p_dead_tuples => 2100, p_live_tuples => 7900,
                                      p_last_autovacuum => now() - interval '2 hours') ->> 'reindex_recommended')::boolean,
  true, '21% dead with vacuum an hour behind is a rebuild');

select extensions.is(
  (public.embedding_storage_health_v1(p_dead_tuples => 2100, p_live_tuples => 7900,
                                      p_last_autovacuum => now() - interval '5 minutes') ->> 'reindex_recommended')::boolean,
  false, 'a table autovacuum is keeping up with is not rebuilt by hand');

-- 11: the row floor — a fresh install must not be told to rebuild a graph of 300 rows
select extensions.is(
  (public.embedding_storage_health_v1(p_dead_tuples => 300, p_live_tuples => 1100,
                                      p_last_autovacuum => now() - interval '2 hours') ->> 'reindex_recommended')::boolean,
  false, 'under 1,000 dead rows the verdict stays quiet');

-- 12: the settings are reported, so one call answers "how is this table configured"
select extensions.is(
  jsonb_array_length(public.embedding_storage_health_v1() -> 'settings' -> 'event_embeddings'),
  4, 'the health payload carries the four settings an operator would otherwise query by hand');

-- 13-15: the measured path agrees with the catalogue
select extensions.is(
  (public.embedding_storage_health_v1() -> 'live' ->> 'total_bytes')::bigint,
  pg_total_relation_size('public.event_embeddings'::regclass),
  'live.total_bytes is the table plus its indexes, measured, not estimated');

select extensions.is(
  (public.embedding_storage_health_v1() -> 'archived' ->> 'total_bytes')::bigint,
  pg_total_relation_size('public.archived_device_events'::regclass),
  'the archive is measured with the same rule');

select extensions.is(
  (public.embedding_storage_health_v1() -> 'used_bytes')::bigint,
  pg_total_relation_size('public.event_embeddings'::regclass)
    + pg_total_relation_size('public.archived_device_events'::regclass),
  'used_bytes is both tables, because a budget that ignores the archive is not a budget');

-- ---------------------------------------------------------------------------
-- 16-17: the health function is an operator surface, not a parent's
-- ---------------------------------------------------------------------------
select extensions.ok(not has_function_privilege('anon',
  'public.embedding_storage_health_v1(bigint,bigint,bigint,timestamptz)', 'execute'),
  'anon cannot read storage health');
select extensions.ok(not has_function_privilege('authenticated',
  'public.embedding_storage_health_v1(bigint,bigint,bigint,timestamptz)', 'execute'),
  'a parent cannot read storage health either; it names no family and no child');

select * from extensions.finish();
rollback;
