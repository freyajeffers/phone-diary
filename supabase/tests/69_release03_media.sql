-- 69 — Release 0.3: consented media, a family-wide pause, and the trust ladder.
--
-- The card's verification gate names five things, and each one has assertions here:
--
--   1. the gate is off until both sign-offs exist, and a control that is off refuses by
--      name instead of doing half its work;
--   2. a capture request is a state machine — silence expires, an expired ask cannot be
--      accepted, and a replayed nonce is refused by the table itself;
--   3. a family pause reaches every eligible phone in one transaction and none of the
--      graduated ones, and a second pause cannot stack on a live one;
--   4. the trust ledger is append-only and graduation is terminal, closing the door on
--      future asks in the same transaction that records it;
--   5. reading a stored capture writes READ_SENSITIVE_DATA before the path is returned,
--      and a viewer is refused before anything about retention is said.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.no_plan();

-- ---------------------------------------------------------------------------
-- Fixtures: two households, two active phones, one viewer, one device identity per phone.
-- ---------------------------------------------------------------------------
insert into auth.users (id, email) values
  ('c1000000-0000-0000-0000-000000000001', 'owner-a@example.test'),
  ('c1000000-0000-0000-0000-000000000002', 'viewer-a@example.test'),
  ('c1000000-0000-0000-0000-000000000003', 'owner-b@example.test'),
  ('c1000000-0000-0000-0000-000000000004', 'phone-one@example.test'),
  ('c1000000-0000-0000-0000-000000000005', 'phone-two@example.test'),
  ('c1000000-0000-0000-0000-000000000006', 'phone-three@example.test');

insert into public.users (id, display_name) values
  ('c1000000-0000-0000-0000-000000000001', 'Ada A'),
  ('c1000000-0000-0000-0000-000000000002', 'Vic A'),
  ('c1000000-0000-0000-0000-000000000003', 'Bea B'),
  ('c1000000-0000-0000-0000-000000000004', 'Phone One'),
  ('c1000000-0000-0000-0000-000000000005', 'Phone Two'),
  ('c1000000-0000-0000-0000-000000000006', 'Phone Three');

insert into public.families (id, name, created_by) values
  ('c2000000-0000-0000-0000-000000000001', 'Release household',
   'c1000000-0000-0000-0000-000000000001'),
  ('c2000000-0000-0000-0000-000000000002', 'Other household',
   'c1000000-0000-0000-0000-000000000003');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('c2000000-0000-0000-0000-000000000001', 'c1000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('c2000000-0000-0000-0000-000000000001', 'c1000000-0000-0000-0000-000000000002', 'viewer', 'active'),
  ('c2000000-0000-0000-0000-000000000002', 'c1000000-0000-0000-0000-000000000003', 'owner', 'active');

insert into public.devices
  (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values
  ('c3000000-0000-0000-0000-000000000001', 'c2000000-0000-0000-0000-000000000001',
   'c1000000-0000-0000-0000-000000000004', 'Phone one', 'key-1', 'fp-1', 'active'),
  ('c3000000-0000-0000-0000-000000000002', 'c2000000-0000-0000-0000-000000000001',
   'c1000000-0000-0000-0000-000000000005', 'Phone two', 'key-2', 'fp-2', 'active'),
  ('c3000000-0000-0000-0000-000000000003', 'c2000000-0000-0000-0000-000000000002',
   'c1000000-0000-0000-0000-000000000006', 'Phone three', 'key-3', 'fp-3', 'active');

-- One published revision and one consent receipt exist before graduation, so the manifest
-- has something to digest rather than being an empty document that hashes well.
insert into public.policies (id, family_id, device_id, current_revision, status, created_by)
values ('c4000000-0000-0000-0000-000000000001', 'c2000000-0000-0000-0000-000000000001',
        'c3000000-0000-0000-0000-000000000001', 1, 'published',
        'c1000000-0000-0000-0000-000000000001');

insert into public.policy_revisions
  (policy_id, family_id, device_id, revision, body, envelope, body_sha256, signature,
   signing_key_id, published_by)
values
  ('c4000000-0000-0000-0000-000000000001', 'c2000000-0000-0000-0000-000000000001',
   'c3000000-0000-0000-0000-000000000001', 1, '{"rules":{}}'::jsonb, '{}'::jsonb,
   repeat('a', 64), 'signature', 'key-1', 'c1000000-0000-0000-0000-000000000001');

insert into public.permission_consents
  (family_id, device_id, category, disclosure_version, enabled, source)
values
  ('c2000000-0000-0000-0000-000000000001', 'c3000000-0000-0000-0000-000000000001',
   'usage', 1, true, 'onboarding');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- 1. Default off, and off means refused by name
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  public.release03_gate() ->> 'enabled', 'false',
  'a database with no sign-off has Release 0.3 switched off');

select extensions.is(
  public.release03_gate() ->> 'legal', 'false',
  'the legal half is reported separately, so the page can say which one is missing');

select extensions.throws_ok(
  $$select public.rpc_request_media_v1('c3000000-0000-0000-0000-000000000001'::uuid, 'photo')$$,
  'PT503', 'FEATURE_DISABLED',
  'asking for a photo is refused while the gate is closed');

select extensions.throws_ok(
  $$select public.rpc_media_playback_v1('c5000000-0000-0000-0000-000000000001'::uuid)$$,
  'PT503', 'FEATURE_DISABLED',
  'media playback is refused while the gate is closed');

select extensions.is(
  public.rpc_issue_family_pause_v1('c2000000-0000-0000-0000-000000000001'::uuid, 3600, 'dinner') ->> 'device_count',
  '2',
  'a family pause succeeds even when media sign-offs are absent');

select extensions.is(
  public.rpc_end_family_pause_v1('c2000000-0000-0000-0000-000000000001'::uuid) ->> 'resumed',
  '2',
  'ending a family pause succeeds even when media sign-offs are absent');

-- ---------------------------------------------------------------------------
-- 2. Both sign-offs, and the gate opens
-- ---------------------------------------------------------------------------
reset role;

insert into public.release_signoffs (name, artifact_sha256, note) values
  ('wp_d4_us_california_legal', repeat('b', 64), 'California review'),
  ('wp_c18_private_storage_buckets', repeat('c', 64), 'Buckets private, verified');

set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.ok(
  (public.release03_gate() ->> 'enabled')::boolean,
  'both sign-offs switch the gate on');

-- ---------------------------------------------------------------------------
-- 3. A capture request: asked once, answered once, lapsing on its own
-- ---------------------------------------------------------------------------
select extensions.is(
  public.rpc_request_media_v1('c3000000-0000-0000-0000-000000000001'::uuid, 'photo') ->> 'state',
  'pending',
  'a parent can ask an active phone for a photo');

select extensions.is(
  (select r.kind from public.media_requests r
   where r.device_id = 'c3000000-0000-0000-0000-000000000001'
   order by r.requested_at desc limit 1),
  'photo',
  'the request carries the kind that was asked for');

select extensions.ok(
  (select r.expires_at - r.requested_at between interval '4 minutes 59 seconds' and interval '5 minutes'
   from public.media_requests r
   where r.device_id = 'c3000000-0000-0000-0000-000000000001'
   order by r.requested_at desc limit 1),
  'the ask lapses five minutes after it was made');

select extensions.throws_ok(
  $$select public.rpc_request_media_v1('c3000000-0000-0000-0000-000000000001'::uuid, 'photo')$$,
  'PT409', 'MEDIA_REQUEST_PENDING',
  'a second ask does not stack on the one already waiting');

select extensions.throws_ok(
  $$select public.rpc_request_media_v1('c3000000-0000-0000-0000-000000000001'::uuid, 'selfie')$$,
  'PT400', 'VALIDATION_FAILED',
  'an unknown capture kind is refused rather than stored');

set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_request_media_v1('c3000000-0000-0000-0000-000000000001'::uuid, 'photo')$$,
  'PT403', 'FORBIDDEN',
  'a viewer cannot ask a child''s phone for media');

set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

-- The unique (device_id, nonce) key is what makes a replay impossible, so prove it directly
-- rather than trusting the RPC never to reuse a nonce. Direct inserts are the operator's
-- surface, so this runs as the owning role, where the table constraint is the only guard.
reset role;

select extensions.throws_ok(
  $$insert into public.media_requests
      (family_id, device_id, kind, nonce, requested_at, expires_at)
    select r.family_id, r.device_id, r.kind, r.nonce, r.requested_at, r.expires_at
    from public.media_requests r
    where r.device_id = 'c3000000-0000-0000-0000-000000000001'
    order by r.requested_at desc limit 1$$,
  '23505', null::text,
  'the same nonce cannot be delivered twice');

-- A request that lapsed while the phone slept. It was never answered, and the only honest
-- outcome is that it is recorded as expired rather than accepted late. One clock reading,
-- because the five-minute window is exact and two readings differ by microseconds.
with t as (select clock_timestamp() as at)
insert into public.media_requests
  (family_id, device_id, requested_by, kind, state, requested_at, expires_at)
select
  'c2000000-0000-0000-0000-000000000001', 'c3000000-0000-0000-0000-000000000001',
  'c1000000-0000-0000-0000-000000000001', 'photo', 'pending',
  t.at - interval '10 minutes', t.at - interval '5 minutes'
from t;

set local role authenticated;

set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_request_media_v1('c3000000-0000-0000-0000-000000000001'::uuid, 'photo')$$,
  'PT404', 'NOT_FOUND',
  'another family cannot ask this phone, and is not told it exists');

-- ---------------------------------------------------------------------------
-- 4. The phone answers; a late answer is an expiry, not a yes
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_respond_media_request_v1(
      (select r.id from public.media_requests r
        where r.device_id = 'c3000000-0000-0000-0000-000000000001'
        order by r.requested_at desc limit 1), 'accepted')$$,
  'PT403', 'FORBIDDEN',
  'a parent cannot answer on the phone''s behalf');

set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000004","role":"authenticated","is_anonymous":true}';

select extensions.is(
  public.rpc_respond_media_request_v1(
    (select r.id from public.media_requests r
      where r.device_id = 'c3000000-0000-0000-0000-000000000001'
        and r.expires_at <= clock_timestamp()
      order by r.requested_at asc limit 1), 'accepted') ->> 'state',
  'expired',
  'a request that lapsed while the phone slept is answered expired, not accepted');

select extensions.is(
  (select r.state from public.media_requests r
   where r.device_id = 'c3000000-0000-0000-0000-000000000001'
     and r.requested_at < clock_timestamp() - interval '5 minutes'
   order by r.requested_at desc limit 1),
  'expired',
  'the late answer is recorded as an expiry, not as a yes');

select extensions.is(
  public.rpc_respond_media_request_v1(
    (select r.id from public.media_requests r
      where r.device_id = 'c3000000-0000-0000-0000-000000000001'
      order by r.requested_at desc limit 1), 'accepted') ->> 'state',
  'accepted',
  'the phone accepts the ask it was given');

select extensions.throws_ok(
  $$select public.rpc_record_media_artifact_v1(
      (select r.id from public.media_requests r
        where r.device_id = 'c3000000-0000-0000-0000-000000000001'
        order by r.requested_at desc limit 1),
      30.5, 1024, repeat('d', 64))$$,
  'PT400', 'VALIDATION_FAILED',
  'thirty and a half seconds is refused: a capture is at most thirty');

select extensions.is(
  public.rpc_record_media_artifact_v1(
    (select r.id from public.media_requests r
      where r.device_id = 'c3000000-0000-0000-0000-000000000001'
      order by r.requested_at desc limit 1),
    12.5, 2048, repeat('d', 64)) ->> 'bucket',
  'media',
  'a twelve-and-a-half second capture is stored in the private media bucket');

select extensions.is(
  (select r.state from public.media_requests r
   where r.device_id = 'c3000000-0000-0000-0000-000000000001'
   order by r.requested_at desc limit 1),
  'completed',
  'recording the artifact completes the request');

select extensions.ok(
  (select a.expires_at - a.created_at = interval '72 hours'
   from public.media_artifacts a
   where a.device_id = 'c3000000-0000-0000-0000-000000000001'
   order by a.created_at desc limit 1),
  'retention is exactly seventy-two hours and is set by the server');

select extensions.ok(
  (select a.storage_path like
          'c2000000-0000-0000-0000-000000000001/' ||
          'c3000000-0000-0000-0000-000000000001/' || r.id::text || '/%'
   from public.media_artifacts a
   join public.media_requests r on r.id = a.request_id
   where a.device_id = 'c3000000-0000-0000-0000-000000000001'
   order by a.created_at desc limit 1),
  'the phone does not name the object path; the server does');

select extensions.throws_ok(
  $$select public.rpc_respond_media_request_v1(
      (select r.id from public.media_requests r
        where r.device_id = 'c3000000-0000-0000-0000-000000000001'
        order by r.requested_at desc limit 1), 'declined')$$,
  'PT409', 'CONFLICT_STATE',
  'a completed request cannot be answered again');

-- ---------------------------------------------------------------------------
-- 5. Playback is a sensitive read, and a viewer is refused before retention is discussed
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.ok(
  (public.rpc_media_playback_v1(
     (select a.id from public.media_artifacts a
      where a.device_id = 'c3000000-0000-0000-0000-000000000001'
      order by a.created_at desc limit 1)) ->> 'path') like '%/%.bin',
  'a parent receives the stored path, not a URL that outlives the decision');

select extensions.is(
  (select count(*)::int from public.audit_log
   where action = 'READ_SENSITIVE_DATA'
     and detail ->> 'category' = 'media'),
  1,
  'the read is written to the audit chain before the path is handed over');

set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_media_playback_v1(
      (select a.id from public.media_artifacts a
       where a.device_id = 'c3000000-0000-0000-0000-000000000001'
       order by a.created_at desc limit 1))$$,
  'PT404', 'NOT_FOUND',
  'a viewer cannot name an artifact at all, so there is nothing to mint from');

set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

-- ---------------------------------------------------------------------------
-- 6. RLS: rows stay inside the household and inside the phone
-- ---------------------------------------------------------------------------
reset role;
-- `requested_at` defaults to clock_timestamp() and the window check is inclusive, so an insert
-- that calls clock_timestamp() twice violates `expires_at <= requested_at + 5 minutes` whenever
-- the two calls land in different microseconds. One stamp, used twice: the fixture is about RLS,
-- not about how fast the machine is.
with stamp as (select clock_timestamp() as ts)
insert into public.media_requests
  (family_id, device_id, requested_by, kind, state, requested_at, expires_at)
select
  'c2000000-0000-0000-0000-000000000002', 'c3000000-0000-0000-0000-000000000003',
  'c1000000-0000-0000-0000-000000000003', 'photo', 'pending',
  stamp.ts, stamp.ts + interval '5 minutes'
from stamp;

set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  (select count(*)::int from public.media_requests
   where family_id = 'c2000000-0000-0000-0000-000000000002'),
  0,
  'another household''s media requests are invisible');

set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000004","role":"authenticated","is_anonymous":true}';

select extensions.is(
  (select count(*)::int from public.media_requests
   where device_id = 'c3000000-0000-0000-0000-000000000002'),
  0,
  'a phone does not see its sibling''s requests');

select extensions.ok(
  (select count(*)::int from public.media_requests
   where device_id = 'c3000000-0000-0000-0000-000000000001') >= 1,
  'a phone sees its own requests');

-- ---------------------------------------------------------------------------
-- 7. The family pause: one transaction, every eligible phone, none graduated
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  public.rpc_record_trust_level_v1('c3000000-0000-0000-0000-000000000002'::uuid, 'graduated', 'handed back') ->> 'to_level',
  'graduated',
  'a phone can be graduated');

select extensions.is(
  public.rpc_issue_family_pause_v1('c2000000-0000-0000-0000-000000000001'::uuid, 3600, 'dinner') ->> 'device_count',
  '1',
  'the pause reaches the one phone that is still managed');

-- Two active phones exist, so the count above is only right if the graduated one was
-- skipped. This states that premise directly instead of inferring it from the number.
select extensions.is(
  (select count(*)::int from public.devices d
   where d.family_id = 'c2000000-0000-0000-0000-000000000001'
     and d.enrollment_state = 'active'),
  2,
  'the household has two active phones to pause');

select extensions.is(
  (select (public.rpc_release03_overview_v1('c2000000-0000-0000-0000-000000000001'::uuid)
             #>> '{pause,device_count}')::int),
  1,
  'the overview reports the live pause with the number of phones it reached');

select extensions.is(
  (select count(*)::int from public.commands
   where family_id = 'c2000000-0000-0000-0000-000000000001'
     and kind = 'pause'
     and payload ->> 'family_pause_id' = (
       select p.id::text from public.family_pauses p
       where p.family_id = 'c2000000-0000-0000-0000-000000000001'
       order by p.paused_at desc limit 1
     )),
  1,
  'exactly one pause command was queued, for the eligible phone');

select extensions.is(
  (select count(*)::int from public.commands
   where device_id = 'c3000000-0000-0000-0000-000000000002'
     and kind = 'pause'
     and payload ->> 'family_pause_id' = (
       select p.id::text from public.family_pauses p
       where p.family_id = 'c2000000-0000-0000-0000-000000000001'
       order by p.paused_at desc limit 1
     )),
  0,
  'the graduated phone was not sent a pause command');

select extensions.throws_ok(
  $$select public.rpc_issue_family_pause_v1('c2000000-0000-0000-0000-000000000001'::uuid, 3600, 'again')$$,
  'PT409', 'FAMILY_ALREADY_PAUSED',
  'a second pause cannot stack on a live one');

select extensions.is(
  public.rpc_end_family_pause_v1('c2000000-0000-0000-0000-000000000001'::uuid) ->> 'resumed',
  '1',
  'ending the pause resumes the phones it reached');

select extensions.ok(
  (select p.ended_at is not null from public.family_pauses p
   where p.family_id = 'c2000000-0000-0000-0000-000000000001'
   order by p.paused_at desc limit 1),
  'the pause row records when it ended');

-- 7b. Family pause stays available when media sign-offs are withdrawn, while consented
-- media capture and playback remain strictly blocked by the gate.
select extensions.is(
  public.rpc_issue_family_pause_v1('c2000000-0000-0000-0000-000000000001'::uuid, 600, 'gate probe') ->> 'device_count',
  '1',
  'a pause is started while the gate is still open');

reset role;
delete from public.release_signoffs;
set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_request_media_v1('c3000000-0000-0000-0000-000000000001'::uuid, 'photo')$$,
  'PT503', 'FEATURE_DISABLED',
  'with the sign-offs withdrawn, media capture is refused');

select extensions.throws_ok(
  $$select public.rpc_media_playback_v1(
      (select a.id from public.media_artifacts a
       where a.device_id = 'c3000000-0000-0000-0000-000000000001'
       order by a.created_at desc limit 1))$$,
  'PT503', 'FEATURE_DISABLED',
  'with the sign-offs withdrawn, media playback is refused');

select extensions.is(
  public.rpc_end_family_pause_v1('c2000000-0000-0000-0000-000000000001'::uuid) ->> 'resumed',
  '1',
  'the pause already running can be ended without media sign-offs');

select extensions.is(
  public.rpc_issue_family_pause_v1('c2000000-0000-0000-0000-000000000001'::uuid, 600, 'ungated') ->> 'device_count',
  '1',
  'a new family pause can be started without media sign-offs');

select extensions.is(
  public.rpc_end_family_pause_v1('c2000000-0000-0000-0000-000000000001'::uuid) ->> 'resumed',
  '1',
  'and that ungated family pause can be ended cleanly');

reset role;
insert into public.release_signoffs (name, artifact_sha256, note) values
  ('wp_d4_us_california_legal', repeat('b', 64), 'California review'),
  ('wp_c18_private_storage_buckets', repeat('c', 64), 'Buckets private, verified');
set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

-- ---------------------------------------------------------------------------
-- 8. The ladder is append-only, and graduation closes the door
-- ---------------------------------------------------------------------------
select extensions.is(
  (public.rpc_record_trust_level_v1('c3000000-0000-0000-0000-000000000001'::uuid, 'guided') ->> 'from_level'),
  null::text,
  'the first rung records that no level existed before it');

select extensions.is(
  public.rpc_record_trust_level_v1('c3000000-0000-0000-0000-000000000001'::uuid, 'balanced') ->> 'from_level',
  'guided',
  'a later rung knows where it came from');

select extensions.throws_ok(
  $$select public.rpc_record_trust_level_v1('c3000000-0000-0000-0000-000000000001'::uuid, 'balanced')$$,
  'PT409', 'CONFLICT_STATE',
  'recording the same rung twice is refused rather than duplicated');

select extensions.is(
  public.rpc_request_media_v1('c3000000-0000-0000-0000-000000000001'::uuid, 'audio') ->> 'state',
  'pending',
  'a phone that is not yet graduated can still be asked');

select extensions.is(
  public.rpc_record_trust_level_v1('c3000000-0000-0000-0000-000000000001'::uuid, 'graduated') ->> 'expired_requests',
  '1',
  'graduating expires any question still waiting');

select extensions.is(
  (select count(*)::int from public.media_requests
   where device_id = 'c3000000-0000-0000-0000-000000000001' and state = 'pending'),
  0,
  'no pending ask survives graduation');

select extensions.throws_ok(
  $$select public.rpc_request_media_v1('c3000000-0000-0000-0000-000000000001'::uuid, 'photo')$$,
  'PT409', 'DEVICE_GRADUATED',
  'a graduated phone is never asked again');

select extensions.throws_ok(
  $$select public.rpc_record_trust_level_v1('c3000000-0000-0000-0000-000000000001'::uuid, 'autonomous')$$,
  'PT409', 'DEVICE_GRADUATED',
  'graduation is terminal; there is no rung after it');

select extensions.throws_ok(
  $$select public.rpc_issue_family_pause_v1('c2000000-0000-0000-0000-000000000001'::uuid, 600, 'nobody')$$,
  'PT409', 'CONFLICT_STATE',
  'a family whose phones have all graduated cannot be paused');

-- ---------------------------------------------------------------------------
-- 9. Retention and immutability of the ledger and the artifact
--
-- These run as the owning role: a client has only SELECT on these tables, so the interesting
-- question is not "is the grant missing" but "does the row still refuse to move when a
-- privileged caller tries", which is what protects a future service-role job.
-- ---------------------------------------------------------------------------
reset role;

select extensions.throws_ok(
  $$update public.trust_level_transitions set to_level = 'guided'
     where device_id = 'c3000000-0000-0000-0000-000000000001'$$,
  'PT403', 'APPEND_ONLY',
  'the trust ledger cannot be rewritten');

select extensions.throws_ok(
  $$update public.media_artifacts set expires_at = expires_at + interval '1 hour'
     where device_id = 'c3000000-0000-0000-0000-000000000001'$$,
  'PT403', 'IMMUTABLE_COLUMNS',
  'a stored capture cannot be kept longer by editing its row');

select extensions.throws_ok(
  $$delete from public.media_artifacts
     where device_id = 'c3000000-0000-0000-0000-000000000001'$$,
  'PT403', 'RETENTION_ACTIVE',
  'a capture cannot be erased before its retention expires');

-- ---------------------------------------------------------------------------
-- 10. The graduation manifest digests what the family already holds
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';
select extensions.ok(
  (public.rpc_graduation_manifest_v1('c3000000-0000-0000-0000-000000000001'::uuid)
     ->> 'manifest_sha256') ~ '^[0-9a-f]{64}$',
  'the manifest carries a sha256 of itself');

select extensions.is(
  (public.rpc_graduation_manifest_v1('c3000000-0000-0000-0000-000000000001'::uuid)
     #>> '{manifest,documents,policy_history,count}')::int,
  1,
  'the manifest counts the policy revision it exported');

select extensions.is(
  (public.rpc_graduation_manifest_v1('c3000000-0000-0000-0000-000000000001'::uuid)
     #>> '{manifest,documents,consent_receipts,count}')::int,
  1,
  'the manifest counts the consent receipt it exported');

select extensions.is(
  (public.rpc_graduation_manifest_v1('c3000000-0000-0000-0000-000000000001'::uuid)
     #>> '{documents,unenroll_report,trust_level}'),
  'graduated',
  'the unenrollment report says the phone graduated');

select extensions.is(
  (select count(*)::int from public.audit_log
   where action = 'GRADUATION_MANIFEST'
     and target_id = 'c3000000-0000-0000-0000-000000000001'),
  4,
  'every manifest request is audited, including the three probes above');

select * from extensions.finish();
rollback;
