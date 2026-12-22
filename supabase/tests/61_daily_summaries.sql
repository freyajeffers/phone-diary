-- 61 — daily summaries, context snapshots, comms metadata and explainable alerts
-- pgTAP: run with `supabase test db`
--
-- What is under test is not "the function runs". It is the four claims the portal makes
-- to a parent:
--
--   1. a summarized day says how complete it is, and a day with nothing is 'degraded'
--      rather than a zero;
--   2. a summary costs less than 500 bytes per device per day, because the free tier is
--      the reason it exists at all;
--   3. context and comms records cannot carry content, and a phone that has not said it
--      holds the permission cannot write comms rows at all;
--   4. an alert can be followed back to the rows it was computed from, and a parent's
--      acknowledgement is recorded once.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(60);

-- ---------------------------------------------------------------------------
-- fixtures
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('a9000000-0000-0000-0000-000000000001'),
  ('a9000000-0000-0000-0000-000000000002'),
  ('a9000000-0000-0000-0000-000000000003'),
  ('a9000000-0000-0000-0000-000000000004'),
  ('a9000000-0000-0000-0000-000000000005');

insert into public.users (id, display_name) values
  ('a9000000-0000-0000-0000-000000000001', 'Parent one'),
  ('a9000000-0000-0000-0000-000000000002', 'Other parent'),
  ('a9000000-0000-0000-0000-000000000003', 'Busy phone'),
  ('a9000000-0000-0000-0000-000000000004', 'Switching phone'),
  ('a9000000-0000-0000-0000-000000000005', 'New phone');

insert into public.families (id, name, created_by, timezone) values
  ('c9000000-0000-0000-0000-000000000001', 'Summary House', 'a9000000-0000-0000-0000-000000000001', 'UTC'),
  ('c9000000-0000-0000-0000-000000000002', 'Other House', 'a9000000-0000-0000-0000-000000000002', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('c9000000-0000-0000-0000-000000000001', 'a9000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('c9000000-0000-0000-0000-000000000002', 'a9000000-0000-0000-0000-000000000002', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem,
                            key_fingerprint, enrollment_state, created_at, last_seen_at, info, timezone)
values
  -- a busy phone with a big day yesterday and two quiet days before it
  ('d9000000-0000-0000-0000-000000000001', 'c9000000-0000-0000-0000-000000000001',
   'a9000000-0000-0000-0000-000000000003', 'Busy phone', 'k', 'fp-61-busy', 'active',
   now() - interval '40 days', now(), '{}'::jsonb, 'UTC'),
  -- a phone whose limit switch was turned off three times in a day, with flat usage
  ('d9000000-0000-0000-0000-000000000002', 'c9000000-0000-0000-0000-000000000001',
   'a9000000-0000-0000-0000-000000000004', 'Switching phone', 'k', 'fp-61-burst', 'active',
   now() - interval '40 days', now(), '{}'::jsonb, 'UTC'),
  -- paired two days ago, with a bucket that predates it
  ('d9000000-0000-0000-0000-000000000003', 'c9000000-0000-0000-0000-000000000001',
   'a9000000-0000-0000-0000-000000000005', 'New phone', 'k', 'fp-61-new', 'active',
   now() - interval '2 days', now(), '{}'::jsonb, 'UTC'),
  -- another household's phone: proves the RLS boundary
  ('d9000000-0000-0000-0000-000000000009', 'c9000000-0000-0000-0000-000000000002',
   null, 'Their phone', 'k', 'fp-61-other', 'active',
   now() - interval '40 days', now(), '{}'::jsonb, 'UTC');

-- Usage: yesterday is 9,000 s against a baseline of 750 s; the day before is partial.
insert into public.usage_buckets (family_id, device_id, local_date, timezone, package_name,
                                  category, foreground_seconds, source, completeness)
values
  ('c9000000-0000-0000-0000-000000000001', 'd9000000-0000-0000-0000-000000000001',
   (now() at time zone 'UTC')::date - 1, 'UTC', 'com.google.android.youtube', 'video', 7200, 'usage_stats', 'complete'),
  ('c9000000-0000-0000-0000-000000000001', 'd9000000-0000-0000-0000-000000000001',
   (now() at time zone 'UTC')::date - 1, 'UTC', 'com.example.chat', 'social', 1800, 'usage_stats', 'complete'),
  ('c9000000-0000-0000-0000-000000000001', 'd9000000-0000-0000-0000-000000000001',
   (now() at time zone 'UTC')::date - 2, 'UTC', 'com.example.chat', 'social', 600, 'usage_stats', 'partial'),
  ('c9000000-0000-0000-0000-000000000001', 'd9000000-0000-0000-0000-000000000001',
   (now() at time zone 'UTC')::date - 4, 'UTC', 'com.example.chat', 'social', 900, 'usage_stats', 'complete'),
  -- flat run of days: no spike
  ('c9000000-0000-0000-0000-000000000001', 'd9000000-0000-0000-0000-000000000002',
   (now() at time zone 'UTC')::date - 1, 'UTC', 'com.example.chat', 'social', 1200, 'usage_stats', 'complete'),
  ('c9000000-0000-0000-0000-000000000001', 'd9000000-0000-0000-0000-000000000002',
   (now() at time zone 'UTC')::date - 2, 'UTC', 'com.example.chat', 'social', 1000, 'usage_stats', 'complete'),
  ('c9000000-0000-0000-0000-000000000001', 'd9000000-0000-0000-0000-000000000002',
   (now() at time zone 'UTC')::date - 3, 'UTC', 'com.example.chat', 'social', 1100, 'usage_stats', 'complete'),
  -- a bucket from before the new phone was paired
  ('c9000000-0000-0000-0000-000000000001', 'd9000000-0000-0000-0000-000000000003',
   (now() at time zone 'UTC')::date - 4, 'UTC', 'com.example.chat', 'social', 4000, 'usage_stats', 'complete');

-- Guard switch-offs: three on the switching phone, one on the busy one.
insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at, retention_expires_at)
values
  ('c9000000-0000-0000-0000-000000000001', 'd9000000-0000-0000-0000-000000000002',
   gen_random_uuid(), 'GUARD_DISABLED', now() - interval '2 hours', now(), now() + interval '70 hours'),
  ('c9000000-0000-0000-0000-000000000001', 'd9000000-0000-0000-0000-000000000002',
   gen_random_uuid(), 'GUARD_DISABLED', now() - interval '3 hours', now(), now() + interval '69 hours'),
  ('c9000000-0000-0000-0000-000000000001', 'd9000000-0000-0000-0000-000000000002',
   gen_random_uuid(), 'GUARD_DISABLED', now() - interval '4 hours', now(), now() + interval '68 hours'),
  ('c9000000-0000-0000-0000-000000000001', 'd9000000-0000-0000-0000-000000000001',
   gen_random_uuid(), 'GUARD_DISABLED', now() - interval '2 hours', now(), now() + interval '70 hours');

insert into public.policies (id, family_id, device_id, current_revision, status, created_by)
values ('b9000000-0000-0000-0000-000000000001', 'c9000000-0000-0000-0000-000000000001',
        'd9000000-0000-0000-0000-000000000001', 1, 'published',
        'a9000000-0000-0000-0000-000000000001');

insert into public.policy_revisions (
  policy_id, family_id, device_id, revision, body, envelope, body_sha256, signature,
  signing_key_id, published_by)
values ('b9000000-0000-0000-0000-000000000001', 'c9000000-0000-0000-0000-000000000001',
        'd9000000-0000-0000-0000-000000000001', 1,
        '{"rules":{"collection":{"required":["usage"]}}}'::jsonb, '{}'::jsonb,
        repeat('1', 64), 'sig', 'test-key', 'a9000000-0000-0000-0000-000000000001');

-- ---------------------------------------------------------------------------
-- the rollup
-- ---------------------------------------------------------------------------
select extensions.is(
  jsonb_typeof(public.job_rollup_daily_summaries_v1(5)),
  'object',
  'the rollup reports what it did');

select extensions.is(
  (select total_foreground_seconds from public.daily_summaries
    where device_id = 'd9000000-0000-0000-0000-000000000001'
      and local_date = (now() at time zone 'UTC')::date - 1),
  9000,
  'yesterday is the sum of the phone''s own buckets');

select extensions.is(
  (select completeness from public.daily_summaries
    where device_id = 'd9000000-0000-0000-0000-000000000001'
      and local_date = (now() at time zone 'UTC')::date - 1),
  'complete',
  'a day whose buckets were all complete is complete');

select extensions.is(
  (select completeness from public.daily_summaries
    where device_id = 'd9000000-0000-0000-0000-000000000001'
      and local_date = (now() at time zone 'UTC')::date - 2),
  'partial',
  'one partial bucket makes the day partial, not complete');

select extensions.ok(
  (select completeness = 'degraded' and total_foreground_seconds = 0 and bucket_rows = 0
     from public.daily_summaries
    where device_id = 'd9000000-0000-0000-0000-000000000001'
      and local_date = (now() at time zone 'UTC')::date - 3),
  'a day the phone reported nothing for is degraded — unknown, not zero use');

select extensions.is(
  (select top_apps -> 0 ->> 'package' from public.daily_summaries
    where device_id = 'd9000000-0000-0000-0000-000000000001'
      and local_date = (now() at time zone 'UTC')::date - 1),
  'com.google.android.youtube',
  'top apps are ordered by time and the biggest is first');

select extensions.ok(
  (select jsonb_array_length(top_apps) <= 3 from public.daily_summaries
    where device_id = 'd9000000-0000-0000-0000-000000000001'
      and local_date = (now() at time zone 'UTC')::date - 1),
  'a summary names at most three apps, because the row has a byte budget');

select extensions.ok(
  (select max(pg_column_size(s.*)) < 500 from public.daily_summaries s
    where s.family_id = 'c9000000-0000-0000-0000-000000000001'),
  'a summary costs less than 500 bytes per device per day');

select extensions.is(
  (select count(*)::int from public.daily_summaries
    where device_id = 'd9000000-0000-0000-0000-000000000001'),
  5,
  'five days of history is five rows, one per day');

-- Idempotence matters on a free tier: an hourly job rewriting unchanged rows is churn.
create temporary table summary_before on commit drop as
  select computed_at from public.daily_summaries
   where device_id = 'd9000000-0000-0000-0000-000000000001'
     and local_date = (now() at time zone 'UTC')::date - 1;

select public.job_rollup_daily_summaries_v1(5);

select extensions.is(
  (select count(*)::int from public.daily_summaries
    where device_id = 'd9000000-0000-0000-0000-000000000001'),
  5,
  'running the rollup again does not stack a second row for the same day');

select extensions.is(
  (select s.computed_at from public.daily_summaries s
    where s.device_id = 'd9000000-0000-0000-0000-000000000001'
      and s.local_date = (now() at time zone 'UTC')::date - 1),
  (select computed_at from summary_before),
  'and an unchanged day is left exactly as it was computed');

select extensions.is(
  (select count(*)::int from public.daily_summaries
    where device_id = 'd9000000-0000-0000-0000-000000000003'
      and local_date = (now() at time zone 'UTC')::date - 4),
  0,
  'a day before the phone was paired is not a day it missed');

-- ---------------------------------------------------------------------------
-- who may read a summary
-- ---------------------------------------------------------------------------
grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"a9000000-0000-0000-0000-000000000002","role":"authenticated"}';

-- KB-S0-1B2 (R12-PG-05): `daily_summaries` has no API-role grant any more — the trend is
-- read through `rpc_family_daily_summaries_v1`, which demands an owner or a parent. Another
-- household now meets a refusal rather than a zero-row count, which is the stronger claim:
-- a zero-row count would pass just as well if the table had been empty.
select extensions.throws_ok(
  $$select count(*) from public.daily_summaries
     where family_id = 'c9000000-0000-0000-0000-000000000001'$$,
  '42501', null,
  'no API role reads a summary through the table, another household included');

select extensions.throws_ok(
  $$select public.rpc_family_daily_summaries_v1('c9000000-0000-0000-0000-000000000001', 7)$$,
  'PT404', 'NOT_FOUND',
  'and the read RPC answers "not found" rather than confirming the family exists');

select extensions.throws_ok(
  $$insert into public.daily_summaries (family_id, device_id, local_date, timezone,
      total_foreground_seconds, completeness)
    values ('c9000000-0000-0000-0000-000000000002', 'd9000000-0000-0000-0000-000000000009',
      current_date, 'UTC', 60, 'complete')$$,
  '42501', null,
  'a client cannot write a summary');

-- the parent of the busy phone reads the trend
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"a9000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  (select jsonb_array_length(d -> 'days') from jsonb_array_elements(
     public.rpc_family_daily_summaries_v1('c9000000-0000-0000-0000-000000000001', 7) -> 'devices') d
    where d ->> 'device_id' = 'd9000000-0000-0000-0000-000000000001'),
  4,
  'the read RPC returns the completed days in the window, and today is separate');

select extensions.is(
  (select count(*)::int
     from jsonb_array_elements(
            public.rpc_family_daily_summaries_v1('c9000000-0000-0000-0000-000000000001', 7) -> 'devices') d,
          jsonb_array_elements(d -> 'days') day
    where d ->> 'device_id' = 'd9000000-0000-0000-0000-000000000001'
      and (day ->> 'provisional')::boolean),
  0,
  'a day nothing has been reported for yet is absent, not a provisional zero');

-- ---------------------------------------------------------------------------
-- context snapshots
-- ---------------------------------------------------------------------------
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"a9000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.is(
  public.rpc_report_context_snapshot_v1('{
    "battery_pct": {"state":"ok","value":72},
    "is_charging": {"state":"ok","value":true},
    "network_type": {"state":"ok","value":"wifi"},
    "dnd_mode": {"state":"permission_denied"},
    "sensors": {"state":"unavailable"}
  }') ->> 'fields',
  '5',
  'a snapshot with real readings and honest gaps is stored, field by field');

select extensions.is(
  (public.rpc_report_context_snapshot_v1('{"battery_pct":{"state":"ok","value":71}}') ->> 'throttled'),
  'true',
  'a second snapshot inside the floor is throttled, not an error the phone would retry');

reset role;

-- Backdate the only snapshot so the floor has passed. The TTL check ties expires_at to
-- captured_at, so both move: a snapshot captured twenty minutes ago still has its seven
-- days from capture.
update public.context_snapshots
   set captured_at = now() - interval '20 minutes',
       expires_at = now() + interval '6 days 23 hours 40 minutes'
 where device_id = 'd9000000-0000-0000-0000-000000000001';

set local role authenticated;

select extensions.is(
  (public.rpc_report_context_snapshot_v1('{"battery_pct":{"state":"ok","value":70}}') ->> 'stored'),
  'true',
  'a snapshot after the interval is stored');

select extensions.throws_ok(
  $$select public.rpc_report_context_snapshot_v1('{"wifi_ssid":{"state":"ok","value":"home"}}')$$,
  'PT400', 'VALIDATION_FAILED',
  'a field nobody defined is refused rather than stored');

select extensions.throws_ok(
  $$select public.rpc_report_context_snapshot_v1('{"battery_pct":{"state":"ok"}}')$$,
  'PT400', 'VALIDATION_FAILED',
  'a field that claims to be ok must carry a value');

select extensions.throws_ok(
  $$select public.rpc_report_context_snapshot_v1('{"battery_pct":{"state":"ok","value":150}}')$$,
  'PT400', 'VALIDATION_FAILED',
  'an impossible percentage is refused by the field''s own vocabulary');

select extensions.throws_ok(
  $$select public.rpc_report_context_snapshot_v1(
      jsonb_build_object('sensors', jsonb_build_object(
        'state', 'ok',
        'value', jsonb_build_object('pad', repeat('x', 1400)))))$$,
  'PT400', 'VALIDATION_FAILED',
  'a sensor blob past its own size bound is refused before it can reach the row');

set local app.storage_budget_bytes = '1024';

select extensions.is(
  (public.rpc_report_context_snapshot_v1('{"battery_pct":{"state":"ok","value":69}}') ->> 'shed'),
  'true',
  'above the storage ceiling a snapshot is shed on purpose, before events are');

reset app.storage_budget_bytes;
reset role;

select extensions.ok(
  (select expires_at between captured_at + interval '6 days 23 hours'
                          and captured_at + interval '7 days'
     from public.context_snapshots
    where device_id = 'd9000000-0000-0000-0000-000000000001'
    order by captured_at desc
    limit 1),
  'a snapshot carries a seven-day clock of its own');

select extensions.throws_ok(
  $$insert into public.context_snapshots (family_id, device_id, local_date, fields, expires_at)
    values ('c9000000-0000-0000-0000-000000000001', 'd9000000-0000-0000-0000-000000000001',
      current_date, '{"battery_pct":{"state":"ok","value":50}}'::jsonb, now() + interval '9 days')$$,
  '23514', null,
  'and the table refuses a snapshot kept longer than seven days');

select extensions.throws_ok(
  $$insert into public.context_snapshots (family_id, device_id, local_date, fields)
    values ('c9000000-0000-0000-0000-000000000001', 'd9000000-0000-0000-0000-000000000001',
      current_date,
      jsonb_build_object('sensors', jsonb_build_object('state', 'ok',
        'value', jsonb_build_object('pad', repeat('y', 2000)))))$$,
  '23514', null,
  'and a snapshot over a kilobyte cannot exist even if a writer skips the RPC');

set local role authenticated;
set local request.jwt.claims = '{"sub":"a9000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.ok(
  (public.rpc_latest_context_snapshot_v1('d9000000-0000-0000-0000-000000000001') ->> 'available')::boolean,
  'the parent reads the latest context snapshot');

reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"a9000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_latest_context_snapshot_v1('d9000000-0000-0000-0000-000000000001')$$,
  'PT404', 'NOT_FOUND',
  'and the other household cannot read it');

-- ---------------------------------------------------------------------------
-- comms metadata
-- ---------------------------------------------------------------------------
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"a9000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_report_comms_metadata_v1(
      jsonb_build_array(jsonb_build_object(
        'kind', 'CALL_LIFECYCLE', 'direction', 'incoming',
        'occurred_at', now() - interval '1 hour',
        'peer_hash', repeat('a', 64), 'duration_seconds', 30)), 'granted')$$,
  'PT403', 'POLICY_DENIES_CATEGORY',
  'a policy that does not collect comms refuses the batch');

reset role;

-- A revision is append-only, like every other policy artefact: opting in is a new
-- revision, never an edit of the one a parent already published.
insert into public.policy_revisions (
  policy_id, family_id, device_id, revision, body, envelope, body_sha256, signature,
  signing_key_id, published_by)
values ('b9000000-0000-0000-0000-000000000001', 'c9000000-0000-0000-0000-000000000001',
        'd9000000-0000-0000-0000-000000000001', 2,
        '{"rules":{"collection":{"required":["usage","comms"]}}}'::jsonb, '{}'::jsonb,
        repeat('2', 64), 'sig', 'test-key', 'a9000000-0000-0000-0000-000000000001');

set local role authenticated;

select extensions.throws_ok(
  $$select public.rpc_report_comms_metadata_v1(
      jsonb_build_array(jsonb_build_object(
        'kind', 'CALL_LIFECYCLE', 'direction', 'incoming',
        'occurred_at', now() - interval '1 hour',
        'peer_hash', repeat('a', 64), 'duration_seconds', 30)), 'granted')$$,
  'PT409', 'CONSENT_REQUIRED',
  'a policy without the child''s own consent refuses the batch');

reset role;

insert into public.permission_consents (family_id, device_id, category, disclosure_version,
                                        enabled, source, granted_at)
values ('c9000000-0000-0000-0000-000000000001', 'd9000000-0000-0000-0000-000000000001',
        'comms', 1, true, 'onboarding', now());

set local role authenticated;

-- KB-S0-1B1 (R12-A8-04): the peer hash must be salted with a per-device label the phone
-- registered, not the family-wide 'family-v1' constant. Registered here as the device, the
-- only session that can.
select extensions.is(
  (public.rpc_register_comms_salt_v1('busyphone-61')) ->> 'label',
  'busyphone-61',
  'the phone registers its own peer-hash salt label');

select extensions.throws_ok(
  $$select public.rpc_report_comms_metadata_v1(
      jsonb_build_array(jsonb_build_object(
        'kind', 'CALL_LIFECYCLE', 'direction', 'incoming',
        'occurred_at', now() - interval '1 hour',
        'peer_hash', repeat('a', 64), 'duration_seconds', 30)), 'unavailable')$$,
  'PT409', 'PERMISSION_REQUIRED',
  'a phone that has not attested the runtime permission refuses its own batch');

-- The RPC refuses a key outside the vocabulary by name (63j owns that rule), so this
-- fixture sends only allowlisted keys and still lands a body-free row: `media_type` is
-- kept, and the trigger's own narrowing is what a body key would hit.
select extensions.is(
  public.rpc_report_comms_metadata_v1(
    jsonb_build_array(
      jsonb_build_object(
        'kind', 'CALL_LIFECYCLE', 'direction', 'incoming',
        'occurred_at', now() - interval '1 hour',
        'peer_hash', repeat('a', 64), 'duration_seconds', 30,
        'meta', jsonb_build_object(
          'media_type', 'audio/ogg',
          'sim', 'primary'))),
    'granted') ->> 'accepted',
  '1',
  'with allowlisted keys the row is stored');

select extensions.is(
  public.rpc_report_comms_metadata_v1(
    jsonb_build_array(
      jsonb_build_object(
        'kind', 'CALL_LIFECYCLE', 'direction', 'incoming',
        'occurred_at', now() - interval '1 hour',
        'peer_hash', repeat('A', 64), 'duration_seconds', 30)),
    'granted') ->> 'duplicate',
  '1',
  'the same call again is a duplicate, not a second row');

reset role;

select extensions.is(
  (select meta from public.comms_metadata
    where device_id = 'd9000000-0000-0000-0000-000000000001'
    order by received_at
    limit 1),
  '{"media_type": "audio/ogg", "sim": "primary"}'::jsonb,
  'the honest metadata is stored as it was sent, key for key');

set local role authenticated;

select extensions.ok(
  not exists (
    select 1 from information_schema.columns
    where table_schema = 'public' and table_name = 'comms_metadata'
      and column_name ~* '(body|text|message|number|address|sender|recipient|audio|transcript)'),
  'the table has no column that could hold a body, a number or a recording');

select extensions.throws_ok(
  $$select public.rpc_report_comms_metadata_v1(
      jsonb_build_array(jsonb_build_object(
        'kind', 'SMS_METADATA', 'direction', 'incoming',
        'occurred_at', now() - interval '1 hour',
        'peer_hash', '+15551234567')), 'granted')$$,
  'PT400', 'VALIDATION_FAILED',
  'a raw phone number wearing a hash''s clothes is refused');

select extensions.throws_ok(
  $$insert into public.comms_metadata (family_id, device_id, kind, occurred_at, peer_hash)
    values ('c9000000-0000-0000-0000-000000000001', 'd9000000-0000-0000-0000-000000000001',
      'SMS_METADATA', now(), repeat('b', 64))$$,
  '42501', null,
  'a client cannot write comms metadata');

reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"a9000000-0000-0000-0000-000000000002","role":"authenticated"}';

-- KB-S0-1A3 / KB-S0-1B1: comms metadata is not readable through the table by any API role,
-- so the cross-household case is a refusal rather than a zero-row count. A zero-row count
-- would pass just as well if the table had been empty, which is the weaker assertion.
select extensions.throws_ok(
  $$ select count(*) from public.comms_metadata
      where family_id = 'c9000000-0000-0000-0000-000000000001' $$,
  '42501', null,
  'another household reads no comms metadata, because nobody reads it through the table');

-- ---------------------------------------------------------------------------
-- explainable alerts
-- ---------------------------------------------------------------------------
reset role;

select public.job_explainable_alerts_v1();

select extensions.is(
  (select count(*)::int from public.alerts
    where device_id = 'd9000000-0000-0000-0000-000000000002'
      and kind = 'GUARD_DISABLED_BURST' and state = 'open'),
  1,
  'three switch-offs in a day raise one burst alert');

select extensions.is(
  (select jsonb_array_length(evidence_refs) from public.alerts
    where device_id = 'd9000000-0000-0000-0000-000000000002'
      and kind = 'GUARD_DISABLED_BURST'),
  3,
  'and it carries the events themselves, one reference per switch-off');

select extensions.ok(
  not exists (
    select 1 from public.alerts
    where device_id = 'd9000000-0000-0000-0000-000000000001'
      and kind = 'GUARD_DISABLED_BURST'),
  'one switch-off is not a burst and raises nothing');

select public.job_explainable_alerts_v1();

select extensions.is(
  (select count(*)::int from public.alerts
    where device_id = 'd9000000-0000-0000-0000-000000000002'
      and kind = 'GUARD_DISABLED_BURST'),
  1,
  'a second run refreshes the same alert instead of stacking another');

select extensions.is(
  (select count(*)::int from public.alerts
    where device_id = 'd9000000-0000-0000-0000-000000000001'
      and kind = 'USAGE_SPIKE'),
  1,
  'a day at twelve times the run of days before it raises a spike');

select extensions.ok(
  (select (evidence ->> 'day_seconds')::int = 9000
          and (evidence ->> 'baseline_seconds')::int = 750
          and jsonb_array_length(evidence_refs) >= 2
     from public.alerts
    where device_id = 'd9000000-0000-0000-0000-000000000001'
      and kind = 'USAGE_SPIKE'),
  'the spike says what it compared — the day, the baseline, and the rows behind both');

select extensions.ok(
  (select bool_and(ref ->> 'type' = 'daily_summary' and (ref ->> 'id') is not null)
     from public.alerts a,
          jsonb_array_elements(a.evidence_refs) ref
    where a.device_id = 'd9000000-0000-0000-0000-000000000001'
      and a.kind = 'USAGE_SPIKE'),
  'and every reference names a row a parent could be shown');

select extensions.is(
  (select count(*)::int from public.alerts
    where device_id = 'd9000000-0000-0000-0000-000000000002'
      and kind = 'USAGE_SPIKE'),
  0,
  'a phone whose days are all alike raises no spike');

select extensions.throws_ok(
  $$insert into public.alerts (family_id, device_id, kind, severity, dedupe_key, evidence)
    values ('c9000000-0000-0000-0000-000000000001', 'd9000000-0000-0000-0000-000000000001',
      'USAGE_SPIKE', 'warning', 'forged-spike', '{}'::jsonb)$$,
  '23514', null,
  'an explainable alert with no evidence reference is refused by the table itself');

set local role authenticated;
set local request.jwt.claims = '{"sub":"a9000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  public.rpc_ack_alert_v1((select id from public.alerts
                            where device_id = 'd9000000-0000-0000-0000-000000000002'
                              and kind = 'GUARD_DISABLED_BURST')) ->> 'state',
  'acknowledged',
  'a parent acknowledges the burst through the same RPC as any other alert');

reset role;

-- The fact ages out after the window rather than resolving because a later run looked
-- somewhere else. The threshold is raised so nothing is re-raised while this is checked.
set local app.guard_burst_threshold = '20';

update public.alerts
   set evidence = jsonb_set(evidence, '{last_at}',
                            to_jsonb(((now() - interval '10 days')::timestamptz)::text))
 where device_id = 'd9000000-0000-0000-0000-000000000002'
   and kind = 'GUARD_DISABLED_BURST';

select public.job_explainable_alerts_v1();
reset app.guard_burst_threshold;

select extensions.is(
  (select state from public.alerts
    where device_id = 'd9000000-0000-0000-0000-000000000002'
      and kind = 'GUARD_DISABLED_BURST'),
  'resolved',
  'a burst older than the fact window resolves itself and records when');

-- ---------------------------------------------------------------------------
-- retention
-- ---------------------------------------------------------------------------
update public.context_snapshots
   set expires_at = now() - interval '1 hour'
 where device_id = 'd9000000-0000-0000-0000-000000000001';

insert into public.alerts (family_id, device_id, kind, severity, dedupe_key, state,
                           resolved_at, created_at)
values ('c9000000-0000-0000-0000-000000000001', 'd9000000-0000-0000-0000-000000000001',
        'DEVICE_SILENT', 'warning', 'old-resolved-61', 'resolved',
        now() - interval '200 days', now() - interval '210 days');

select public.job_retention_v1();

select extensions.is(
  (select count(*)::int from public.context_snapshots
    where device_id = 'd9000000-0000-0000-0000-000000000001'),
  0,
  'the retention sweep deletes context snapshots past their seven-day clock');

select extensions.is(
  (select count(*)::int from public.alerts where dedupe_key = 'old-resolved-61'),
  0,
  'and resolved alerts past the 180-day window');

-- ---------------------------------------------------------------------------
-- the job is wired like every other job
-- ---------------------------------------------------------------------------
create temporary table rollup_run on commit drop as
  select public.job_run_v1('rollups') as result;

select extensions.ok(
  (select result ? 'rollup' and result ? 'alerts' and result ? 'shed' from rollup_run),
  'the rollup job runs through job_run_v1 with its three parts reported');

select extensions.ok(
  (select last_success_at is not null and cadence = interval '1 hour'
     from public.job_runs where job = 'rollups'),
  'and its run and its cadence are recorded, so a stalled rollup raises JOB_STALE');

select extensions.throws_ok(
  $$select public.job_run_v1('no_such_job')$$,
  'PT400', 'VALIDATION_FAILED',
  'a job name that does not exist is a deployment error, not a recorded failure');


-- ---------------------------------------------------------------------------
-- enforcement decisions
-- ---------------------------------------------------------------------------
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"a9000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.is(
  public.rpc_report_enforcement_decisions_v1(jsonb_build_array(
    jsonb_build_object('outcome', 'blocked', 'rule_id', 'limit:com.example.chat', 'reason_code', 'DAILY_LIMIT'),
    jsonb_build_object('outcome', 'allowed', 'reason_code', 'NOT_OVERRIDDEN')
  )) ->> 'accepted',
  '2',
  'the phone''s enforcement outcomes are reported, one row each');

select extensions.is(
  public.rpc_report_enforcement_decisions_v1(jsonb_build_array(
    jsonb_build_object('outcome', 'blocked', 'rule_id', 'limit:x', 'reason_code', ''),
    jsonb_build_object('outcome', 'sideways', 'reason_code', 'X'),
    jsonb_build_object('outcome', 'degraded', 'rule_id', repeat('r', 200), 'reason_code', 'R')
  )) ->> 'rejected',
  '3',
  'a decision without a reason, with an unknown outcome, or with an overlong rule is refused rather than stored');

reset role;

insert into public.enforcement_decisions (family_id, device_id, outcome, reason_code, decided_at)
values ('c9000000-0000-0000-0000-000000000001', 'd9000000-0000-0000-0000-000000000001',
        'blocked', 'OLD-DECISION', now() - interval '200 days');

select public.job_retention_v1();

select extensions.is(
  (select count(*)::int from public.enforcement_decisions
    where reason_code = 'OLD-DECISION'),
  0,
  'retention sweeps enforcement decisions past the 180-day window');

select * from extensions.finish();

rollback;
