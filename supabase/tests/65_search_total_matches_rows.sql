-- 65 — a search result's total counts the rows it actually returns
-- pgTAP: run with `supabase test db`
--
-- The envelope carries `total` for the pager and `results` for the page. In semantic mode
-- they were computed from different predicates: the list from "has a vector", the count
-- from "has a vector AND the words match". A page could show ten matches while the count
-- said one, and a parent paging forward got an empty second page. One predicate now serves
-- both, and this file pins each mode's answer.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(3);

-- ---------------------------------------------------------------------------
-- Fixtures: one household, one phone, three embedded events, one word match
-- ---------------------------------------------------------------------------
insert into auth.users (id) values ('a6500000-0000-0000-0000-000000000001');
insert into public.users (id, display_name)
values ('a6500000-0000-0000-0000-000000000001', 'Search operator');

insert into public.families (id, name, created_by, timezone)
values ('c6500000-0000-0000-0000-000000000001', 'Search House',
        'a6500000-0000-0000-0000-000000000001', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status)
values ('c6500000-0000-0000-0000-000000000001', 'a6500000-0000-0000-0000-000000000001',
        'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint,
                            enrollment_state, created_at, timezone)
values ('d6500000-0000-0000-0000-000000000001', 'c6500000-0000-0000-0000-000000000001',
        null, 'Search phone', 'k', 'fp-65', 'active', now(), 'UTC');

-- The consent trigger strips the text key without this row, which would make the word
-- match in this test impossible rather than unlikely.
insert into public.permission_consents (family_id, device_id, category, disclosure_version,
                                        enabled, source, granted_at)
values ('c6500000-0000-0000-0000-000000000001', 'd6500000-0000-0000-0000-000000000001',
        'notification_text', 1, true, 'settings', now());

insert into public.device_events (id, family_id, device_id, event_id, event_type, observed_at,
                                  recorded_at, payload, retention_expires_at)
values
  ('e6500000-0000-0000-0000-000000000001', 'c6500000-0000-0000-0000-000000000001',
   'd6500000-0000-0000-0000-000000000001', 'e6500000-0000-0000-0000-000000000001',
   'NOTIFICATION_POSTED', now(), now(),
   '{"package_name":"com.example.a","label":"A","text":"algebra worksheet due friday"}',
   now() + interval '1 day'),
  ('e6500000-0000-0000-0000-000000000002', 'c6500000-0000-0000-0000-000000000001',
   'd6500000-0000-0000-0000-000000000001', 'e6500000-0000-0000-0000-000000000002',
   'NOTIFICATION_POSTED', now(), now(),
   '{"package_name":"com.example.b","label":"B","text":"milk and eggs"}',
   now() + interval '1 day'),
  ('e6500000-0000-0000-0000-000000000003', 'c6500000-0000-0000-0000-000000000001',
   'd6500000-0000-0000-0000-000000000001', 'e6500000-0000-0000-0000-000000000003',
   'NOTIFICATION_POSTED', now(), now(),
   '{"package_name":"com.example.c","label":"C","text":"bus timetable"}',
   now() + interval '1 day');

insert into public.event_embeddings (event_row_id, embedding)
select e.id,
       (select array_agg((case when e.id = 'e6500000-0000-0000-0000-000000000001' then 0.9 else 0.1 end * g / 768.0)::real)
          from generate_series(1, 768) g)::vector::halfvec
from public.device_events e
where e.device_id = 'd6500000-0000-0000-0000-000000000001';

set local request.jwt.claims = '{"sub":"a6500000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  (public.rpc_search_events_v2(
     p_device => 'd6500000-0000-0000-0000-000000000001',
     p_query => 'algebra',
     p_mode => 'semantic',
     p_embedding => (select embedding::vector from public.event_embeddings
                      where event_row_id = 'e6500000-0000-0000-0000-000000000001')) ->> 'total')::int,
  3, 'semantic search counts every embedded row it may return, not only the word matches');

select extensions.is(
  jsonb_array_length((public.rpc_search_events_v2(
     p_device => 'd6500000-0000-0000-0000-000000000001',
     p_query => 'algebra',
     p_mode => 'semantic',
     p_embedding => (select embedding::vector from public.event_embeddings
                      where event_row_id = 'e6500000-0000-0000-0000-000000000001'))) -> 'results'),
  3, 'and returns them all, so the page and the count agree');

select extensions.is(
  (public.rpc_search_events_v2(
     p_device => 'd6500000-0000-0000-0000-000000000001',
     p_query => 'algebra',
     p_mode => 'hybrid',
     p_embedding => (select embedding::vector from public.event_embeddings
                      where event_row_id = 'e6500000-0000-0000-0000-000000000001')) ->> 'total')::int,
  3, 'hybrid unions lexical and embedded rows, and the count still matches the returned page');

select * from extensions.finish();
rollback;
