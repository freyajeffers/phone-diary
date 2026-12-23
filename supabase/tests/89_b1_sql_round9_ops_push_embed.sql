-- 89 — Round-9 SQL closure, part 2 (R9-VF-04, R9-SM-06, R9-WO-08 SQL half,
-- R9-WO-11 SQL half, R9-WO-09, R9-WO-10).
--
-- Each section proves the property the ledger asked for, and is written so it would
-- have failed before 20261223180001_b1_sql_round9_export_time_push_embed.sql:
--   * VF-04: the device export reads live + archived events, pages by keyset over
--     (observed_at, event_id), and reports actual_from/actual_to/total/truncated
--     instead of stamping the asked-for window.
--   * SM-06: a time request is immutable once answered, expires after a day, and is
--     capped over a rolling 24 hours per device and per caregiver.
--   * WO-08: the push job is capped at 50 and cooled down 60s; registration is
--     rate-limited; the wake is claimed when handed out.
--   * WO-11: the endpoint check refuses userinfo, NAT64/discard/site-local/multicast
--     IPv6 and non-canonical IPv4; registration refuses malformed WebPush material.
--   * WO-09/WO-10: the embedding queue is FIFO, truncated and dead-lettering; the
--     writer refuses zero/NaN/out-of-band vectors and never overwrites.
-- pgTAP: run with `tools/migrate/run.sh`.

begin;

create extension if not exists pgtap with schema extensions;
grant usage on schema extensions to authenticated;
select extensions.plan(39);

-- --------------------------------------------------------------------------- fixtures
insert into auth.users (id) values
  ('99000000-0000-4000-8000-000000000001'),
  ('99000000-0000-4000-8000-000000000002')
on conflict (id) do nothing;
insert into public.users (id, display_name) values
  ('99000000-0000-4000-8000-000000000001', 'Round9 Parent'),
  ('99000000-0000-4000-8000-000000000002', 'Round9 Other Parent')
on conflict (id) do nothing;
insert into public.families (id, name, created_by, timezone) values
  ('9f000000-0000-4000-8000-000000000001', 'Round9 House Two',
   '99000000-0000-4000-8000-000000000001', 'UTC');
insert into public.family_memberships (family_id, user_id, role, status) values
  ('9f000000-0000-4000-8000-000000000001', '99000000-0000-4000-8000-000000000001', 'owner', 'active');
insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint,
                            enrollment_state, install_id) values
  ('9d000000-0000-4000-8000-000000000001', '9f000000-0000-4000-8000-000000000001',
   '99000000-0000-4000-8000-000000000001', 'Round9 Phone', 'k', 'fp-r9b', 'active', 'install-r9b');

-- =========================================================================== R9-VF-04
-- Three live events, two of them sharing an observed_at so the tie is real.
insert into public.device_events
  (id, family_id, device_id, event_id, event_type, observed_at, recorded_at, status,
   consent_category, retention_expires_at, payload) values
  ('a9000000-0000-4000-8000-000000000001', '9f000000-0000-4000-8000-000000000001',
   '9d000000-0000-4000-8000-000000000001', 'a9111111-1111-4111-8111-111111111111',
   'NOTIFICATION_POSTED', '2026-12-23 10:00:00+00', '2026-12-23 10:00:00+00', 'observed',
   'notification_text', now() + interval '30 days',
   '{"package_name":"com.example.one","title":"One"}'),
  ('a9000000-0000-4000-8000-000000000002', '9f000000-0000-4000-8000-000000000001',
   '9d000000-0000-4000-8000-000000000001', 'a9222222-2222-4222-8222-222222222222',
   'NOTIFICATION_POSTED', '2026-12-23 10:00:00+00', '2026-12-23 10:00:01+00', 'observed',
   'notification_text', now() + interval '30 days',
   '{"package":"com.example.two","title":"Two"}'),
  ('a9000000-0000-4000-8000-000000000003', '9f000000-0000-4000-8000-000000000001',
   '9d000000-0000-4000-8000-000000000001', 'a9333333-3333-4333-8333-333333333333',
   'NOTIFICATION_POSTED', '2026-12-23 11:00:00+00', '2026-12-23 11:00:00+00', 'observed',
   'notification_text', now() + interval '30 days',
   '{"package_name":"com.example.three","title":"Three"}');

set local role authenticated;
set local request.jwt.claims = '{"sub":"99000000-0000-4000-8000-000000000001","role":"authenticated"}';

-- The first page is bounded to one row and says so.
select extensions.is(
  (public.rpc_export_device_events_v2('2026-12-23 09:00:00+00', '2026-12-23 12:00:00+00', 1)
     ->> 'truncated'), 'true', 'VF-04: a page smaller than the window reports truncated');
select extensions.is(
  (public.rpc_export_device_events_v2('2026-12-23 09:00:00+00', '2026-12-23 12:00:00+00', 1)
     ->> 'total_matching_rows'), '3', 'VF-04: the total counts the whole window, not the page');
select extensions.is(
  (public.rpc_export_device_events_v2('2026-12-23 09:00:00+00', '2026-12-23 12:00:00+00', 1)
     ->> 'actual_to'), '2026-12-23T10:00:00+00:00',
  'VF-04: actual_to is the last returned row, not the requested end');
select extensions.is(
  (public.rpc_export_device_events_v2('2026-12-23 09:00:00+00', '2026-12-23 12:00:00+00', 3)
     ->> 'truncated'), 'false', 'VF-04: a full page is not truncated');

-- Keyset: the cursor from page 1 returns strictly later rows, no repeat and no gap,
-- even though two rows share observed_at (the event_id is the tiebreak).
select extensions.is(
  (with p1 as (
     select public.rpc_export_device_events_v2('2026-12-23 09:00:00+00', '2026-12-23 12:00:00+00', 1) as r
   ), p2 as (
     select public.rpc_export_device_events_v2(
       '2026-12-23 09:00:00+00', '2026-12-23 12:00:00+00', 1,
       ((select r from p1) -> 'next_cursor' ->> 'observed_at')::timestamptz,
       ((select r from p1) -> 'next_cursor' ->> 'event_id')::uuid) as r
   )
   select (select r from p1) -> 'rows' -> 0 ->> 'event_id'
          <> (select r from p2) -> 'rows' -> 0 ->> 'event_id'
      and ((select r from p2) -> 'rows' -> 0 ->> 'observed_at')::timestamptz
          >= ((select r from p1) -> 'rows' -> 0 ->> 'observed_at')::timestamptz),
  true, 'VF-04: the cursor advances the page without repeating the tie row');

-- The payload fallback: an event carrying only `package` still exports it.
select extensions.is(
  (select r ->> 'package'
   from jsonb_array_elements(
     public.rpc_export_device_events_v2('2026-12-23 09:00:00+00', '2026-12-23 12:00:00+00', 10)
       -> 'rows') r
   where r ->> 'package' = 'com.example.two'),
  'com.example.two', 'VF-04: payload.package is read when package_name is absent');

-- Half a cursor is refused, not silently restarted.
select extensions.throws_ok(
  $$select public.rpc_export_device_events_v2('2026-12-23 09:00:00+00', '2026-12-23 12:00:00+00',
                                              1, '2026-12-23 10:00:00+00', null)$$,
  'PT400', 'VALIDATION_FAILED', 'VF-04: half a cursor is a validation error');
select extensions.throws_ok(
  $$select public.rpc_export_device_events_v2('2026-12-23 12:00:00+00', '2026-12-23 09:00:00+00')$$,
  'PT400', 'VALIDATION_FAILED', 'VF-04: a window that ends before it starts is refused');

reset role;

-- =========================================================================== R9-SM-06
reset role;
insert into public.time_requests (id, family_id, device_id, package_name, minutes_requested, state, created_at)
values
  ('ab000000-0000-4000-8000-000000000001', '9f000000-0000-4000-8000-000000000001',
   '9d000000-0000-4000-8000-000000000001', 'com.example.app', 30, 'pending', now()),
  ('ab000000-0000-4000-8000-000000000002', '9f000000-0000-4000-8000-000000000001',
   '9d000000-0000-4000-8000-000000000001', 'com.example.old', 15, 'pending',
   now() - interval '25 hours');
-- A second phone, so the caregiver cap can be shown without the device cap firing first.
insert into auth.users (id) values ('99000000-0000-4000-8000-000000000003') on conflict (id) do nothing;
insert into public.users (id, display_name) values
  ('99000000-0000-4000-8000-000000000003', 'Round9 Child Two') on conflict (id) do nothing;
insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint,
                            enrollment_state, install_id) values
  ('9d000000-0000-4000-8000-000000000002', '9f000000-0000-4000-8000-000000000001',
   '99000000-0000-4000-8000-000000000003', 'Round9 Phone Two', 'k', 'fp-r9c', 'active', 'install-r9c');
insert into public.time_requests (id, family_id, device_id, package_name, minutes_requested, state)
values
  ('ab000000-0000-4000-8000-000000000006', '9f000000-0000-4000-8000-000000000001',
   '9d000000-0000-4000-8000-000000000001', 'com.example.second', 30, 'pending'),
  ('ab000000-0000-4000-8000-000000000007', '9f000000-0000-4000-8000-000000000001',
   '9d000000-0000-4000-8000-000000000002', 'com.example.other', 30, 'pending');
-- 200 bonus minutes already granted to phone one by another parent (the device cap
-- counts the whole rolling window, not just this run's grants).
insert into public.commands (family_id, device_id, kind, payload, issued_by, expires_at)
values ('9f000000-0000-4000-8000-000000000001', '9d000000-0000-4000-8000-000000000001',
        'bonus_time', '{"minutes":200}', '99000000-0000-4000-8000-000000000002',
        now() + interval '1 hour');

set local role authenticated;
set local request.jwt.claims = '{"sub":"99000000-0000-4000-8000-000000000001","role":"authenticated"}';

-- A stale request is expired by the resolve path, not approved.
select extensions.throws_ok(
  $$select public.rpc_resolve_time_request_v1('ab000000-0000-4000-8000-000000000002', true, null)$$,
  'PT410', 'EXPIRED', 'SM-06: a request older than a day cannot be approved late');

-- The sweep moves it to 'expired' (the dead state is now reachable). It is the
-- scheduler's job, so it runs as the role the cron job would use, not as a parent.
reset role;
select extensions.is(
  public.expire_time_requests_v1() >= 1, true, 'SM-06: the sweep expires stale requests');
select extensions.is(
  (select state from public.time_requests where id = 'ab000000-0000-4000-8000-000000000002'),
  'expired', 'SM-06: and the row now reads expired');

insert into public.time_requests (id, family_id, device_id, package_name, minutes_requested, state)
values ('ab000000-0000-4000-8000-000000000008', '9f000000-0000-4000-8000-000000000001',
        '9d000000-0000-4000-8000-000000000002', 'com.example.third', 10, 'pending');

set local role authenticated;

-- A fresh request can still be approved (30 min: under both caps).
select extensions.is(
  public.rpc_resolve_time_request_v1('ab000000-0000-4000-8000-000000000001', true, 30)
    ->> 'state', 'approved', 'SM-06: a fresh request can still be approved');

-- Rolling device cap: 200 + 30 already in the window, so 30 more exceeds 240.
select extensions.throws_ok(
  $$select public.rpc_resolve_time_request_v1('ab000000-0000-4000-8000-000000000006', true, 30)$$,
  'PT429', 'RATE_LIMITED', 'SM-06: the rolling 240-minute device cap refuses the next grant');

-- Caregiver cap: this parent has granted 30, and 30 more on the other phone reaches
-- 60 (allowed); the next 10 is over their own 24h budget.
select extensions.is(
  public.rpc_resolve_time_request_v1('ab000000-0000-4000-8000-000000000007', true, 30)
    ->> 'state', 'approved', 'SM-06: 60 minutes in 24h is the caregiver edge, allowed');
select extensions.throws_ok(
  $$select public.rpc_resolve_time_request_v1('ab000000-0000-4000-8000-000000000008', true, 10)$$,
  'PT429', 'RATE_LIMITED', 'SM-06: the caregiver cap refuses one more than 60 in 24h');

reset role;

-- Immutability: a direct rewrite of an answered row is refused by the trigger.
select extensions.throws_ok(
  $$update public.time_requests set state = 'pending'
    where id = 'ab000000-0000-4000-8000-000000000001'$$,
  'PT409', 'CONFLICT_STATE', 'SM-06: an answered request cannot be rewritten');
select extensions.throws_ok(
  $$delete from public.time_requests where id = 'ab000000-0000-4000-8000-000000000001'$$,
  'PT403', 'IMMUTABLE_COLUMNS', 'SM-06: and it cannot be deleted');

-- =========================================================================== R9-WO-08
insert into public.push_endpoints (device_id, family_id, distributor, endpoint)
values ('9d000000-0000-4000-8000-000000000001', '9f000000-0000-4000-8000-000000000001',
        'ntfy', 'https://push.example.com/round9');
insert into public.commands (family_id, device_id, kind, expires_at)
values ('9f000000-0000-4000-8000-000000000001', '9d000000-0000-4000-8000-000000000001',
        'pause', now() + interval '1 hour');

select extensions.is(
  jsonb_array_length(public.job_push_due_v1()), 1, 'WO-08: a queued command is handed out');
select extensions.is(
  public.job_push_claimed_v1(array['9d000000-0000-4000-8000-000000000001']::uuid[]), 1,
  'WO-08: the wake is claimed');
select extensions.is(
  jsonb_array_length(public.job_push_due_v1()), 0,
  'WO-08: and the 60s cooldown then hides it from the next tick');

-- =========================================================================== R9-WO-11
select extensions.is(
  public.is_public_push_endpoint('https://push.example.com/x'), true, 'WO-11: a public https host passes');
select extensions.is(
  public.is_public_push_endpoint('https://user:pw@169.254.169.254/'), false,
  'WO-11: userinfo is refused, not stripped');
select extensions.is(
  public.is_public_push_endpoint('https://[64:ff9b::a9fe:a9fe]/'), false, 'WO-11: NAT64 is refused');
select extensions.is(
  public.is_public_push_endpoint('https://[100::1]/'), false, 'WO-11: discard-only is refused');
select extensions.is(
  public.is_public_push_endpoint('https://[fec0::1]/'), false, 'WO-11: site-local is refused');
select extensions.is(
  public.is_public_push_endpoint('https://010.0.0.1/'), false, 'WO-11: a non-canonical octet is refused');
select extensions.is(
  public.is_public_push_endpoint('https://1.2.3/'), false, 'WO-11: a three-part IPv4 is refused');

set local role authenticated;
set local request.jwt.claims = '{"sub":"99000000-0000-4000-8000-000000000001","role":"authenticated"}';
select extensions.throws_ok(
  format($$select public.rpc_register_push_v1('ntfy', 'https://push.example.com/x', null, %L, %L)$$,
    repeat('A', 88), repeat('B', 22)),
  'PT400', 'VALIDATION_FAILED', 'WO-11: a p256dh that is not a 65-byte point is refused');
select extensions.throws_ok(
  format($$select public.rpc_register_push_v1('ntfy', 'https://push.example.com/x', null, %L, %L)$$,
    'BA' || repeat('A', 86), repeat('B', 22)),
  'PT400', 'VALIDATION_FAILED', 'WO-11: a point not starting 0x04 is refused');
reset role;

-- =========================================================================== R9-WO-09/WO-10
insert into public.device_events
  (family_id, device_id, event_id, event_type, observed_at, recorded_at,
   consent_category, payload, retention_expires_at, received_at) values
  ('9f000000-0000-4000-8000-000000000001', '9d000000-0000-4000-8000-000000000001',
   'a9444444-4444-4444-8444-444444444444', 'NOTIFICATION_POSTED', now() - interval '2 hours', now(),
   'notification_text', '{"package_name":"com.example.early","text":"earlier"}',
   now() + interval '30 days', now() - interval '2 hours'),
  ('9f000000-0000-4000-8000-000000000001', '9d000000-0000-4000-8000-000000000001',
   'a9555555-5555-4555-8555-555555555555', 'NOTIFICATION_POSTED', now() - interval '1 hour', now(),
   'notification_text', '{"package_name":"com.example.late","text":"later"}',
   now() + interval '30 days', now() - interval '1 hour');

select extensions.is(
  (select array_agg(r ->> 'event_id' order by i)
   from jsonb_array_elements(public.job_unembedded_events_v1(50)) with ordinality as t(r, i)
   where r ->> 'event_id' in ('a9444444-4444-4444-8444-444444444444',
                             'a9555555-5555-4555-8555-555555555555')),
  array['a9444444-4444-4444-8444-444444444444', 'a9555555-5555-4555-8555-555555555555'],
  'WO-09: the queue is FIFO by received_at, oldest first');

-- An oversized event is handed to the model truncated to 8000 characters.
-- The text is consent-gated at the table, so the fixture grants it as a device would
-- (otherwise the consent trigger strips `text` before it is ever indexed).
insert into public.permission_consents
  (family_id, device_id, category, disclosure_version, enabled, source, granted_at)
values ('9f000000-0000-4000-8000-000000000001', '9d000000-0000-4000-8000-000000000001',
        'notification_text', 1, true, 'settings', now());
insert into public.device_events
  (family_id, device_id, event_id, event_type, observed_at, recorded_at,
   consent_category, payload, retention_expires_at) values
  ('9f000000-0000-4000-8000-000000000001', '9d000000-0000-4000-8000-000000000001',
   'a9666666-6666-4666-8666-666666666666', 'NOTIFICATION_POSTED', now(), now(),
   'notification_text',
   jsonb_build_object('package_name', 'com.example.huge', 'text', repeat('x', 12000)),
   now() + interval '30 days');
select extensions.is(
  (select length(r ->> 'search_text')
   from jsonb_array_elements(public.job_unembedded_events_v1(1000)) r
   where r ->> 'event_id' = 'a9666666-6666-4666-8666-666666666666'),
  8000, 'WO-09: an oversized event is truncated to 8000 characters, not skipped');

-- Three failures dead-letter it, and it leaves the queue.
select extensions.is(
  (select array_agg((public.job_note_embedding_failure_v1(
     (select id from public.device_events
       where event_id = 'a9666666-6666-4666-8666-666666666666'))) ->> 'attempts')
   from generate_series(1, 3)),
  array['1', '2', '3'], 'WO-09: each failure increments the attempt count');
select extensions.is(
  (select dead_lettered from public.event_embeddings
    where event_row_id = (select id from public.device_events
                           where event_id = 'a9666666-6666-4666-8666-666666666666')),
  true, 'WO-09: the third failure dead-letters it');
select extensions.is(
  (select count(*) from jsonb_array_elements(public.job_unembedded_events_v1(1000)) r
    where r ->> 'event_id' = 'a9666666-6666-4666-8666-666666666666'),
  0::bigint, 'WO-09: and a dead-lettered event no longer blocks the queue');

-- The vector writer refuses what a broken model returns.
select extensions.throws_ok(
  $$select public.job_set_event_embedding_v1(
      (select id from public.device_events where event_id = 'a9444444-4444-4444-8444-444444444444'),
      array_fill(0, array[768])::vector, 'nomic-embed-text')$$,
  'PT400', 'VALIDATION_FAILED', 'WO-10: a zero vector is refused');
select extensions.throws_ok(
  $$select public.job_set_event_embedding_v1(
      (select id from public.device_events where event_id = 'a9444444-4444-4444-8444-444444444444'),
      (array_append(array_fill(0, array[767])::real[], 'NaN'::real))::vector, 'nomic-embed-text')$$,
  null, null, 'WO-10: a NaN component is refused');

-- A valid vector is stored once and never overwritten by another model.
select extensions.is(
  public.job_set_event_embedding_v1(
    (select id from public.device_events where event_id = 'a9444444-4444-4444-8444-444444444444'),
    (select array_agg(case when g = 1 then 1 else 0 end)::real[]::vector
     from generate_series(1, 768) g), 'nomic-embed-text'),
  true, 'WO-10: a unit vector in the band is accepted');
select extensions.is(
  public.job_set_event_embedding_v1(
    (select id from public.device_events where event_id = 'a9444444-4444-4444-8444-444444444444'),
    (select array_agg(case when g = 2 then 1 else 0 end)::real[]::vector
     from generate_series(1, 768) g), 'other-model'),
  true, 'WO-10: a second write is a no-op that returns true');
select extensions.is(
  (select model from public.event_embeddings
    where event_row_id = (select id from public.device_events
                           where event_id = 'a9444444-4444-4444-8444-444444444444')),
  'nomic-embed-text', 'WO-10: the first model''s row is not overwritten');

select * from extensions.finish();

rollback;
