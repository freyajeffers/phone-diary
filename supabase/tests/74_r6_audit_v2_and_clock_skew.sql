-- 74 — Rounds 3–6: a versioned audit hash, server-anchored retention, and the skew receipt.
-- pgTAP: run with `npx supabase test db`
--
-- Three claims, each asserted twice where it can be: once in the catalogue (the column and
-- the constraint exist, the event type is allowed) and once behaviourally (a v2 entry
-- verifies, a v1 entry still verifies, a retargeted v2 entry does not, retention is the
-- server's and not the phone's, and an out-of-budget batch files exactly one receipt).
begin;

create extension if not exists pgtap with schema extensions;

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

select extensions.plan(19);

-- ---------------------------------------------------------------------------
-- fixtures: one household with a phone, and a second household used as the forge
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('f9000000-0000-0000-0000-000000000001'),
  ('f9000000-0000-0000-0000-000000000002');

insert into public.users (id, display_name) values
  ('f9000000-0000-0000-0000-000000000001', 'Parent R6'),
  ('f9000000-0000-0000-0000-000000000002', 'Phone R6');

insert into public.families (id, name, created_by, timezone) values
  ('f9100000-0000-0000-0000-00000000000a', 'House R6', 'f9000000-0000-0000-0000-000000000001', 'UTC'),
  ('f9100000-0000-0000-0000-00000000000b', 'Forge R6', 'f9000000-0000-0000-0000-000000000001', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('f9100000-0000-0000-0000-00000000000a', 'f9000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('f9100000-0000-0000-0000-00000000000b', 'f9000000-0000-0000-0000-000000000001', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state) values
  ('f9200000-0000-0000-0000-00000000000a', 'f9100000-0000-0000-0000-00000000000a',
   'f9000000-0000-0000-0000-000000000002', 'Phone R6', 'key-r6', 'fp-r6', 'active');

-- ---------------------------------------------------------------------------
-- 1–3. The column, its default, and a vocabulary that is actually closed.
-- ---------------------------------------------------------------------------
select extensions.ok(
  exists (
    select 1 from information_schema.columns
    where table_schema = 'public' and table_name = 'audit_log' and column_name = 'hash_version'
  ),
  'audit_log carries hash_version'
);

select extensions.is(
  (select column_default from information_schema.columns
    where table_schema = 'public' and table_name = 'audit_log' and column_name = 'hash_version'),
  '1',
  'an insert that names no version is a version-1 row, so no writer can silently claim v2');

select extensions.throws_ok(
  $$insert into public.audit_log (family_id, actor_type, action, hash_version, prev_hash, entry_hash)
    values ('f9100000-0000-0000-0000-00000000000a', 'user', 'SOMETHING', 3, 'x', 'y')$$,
  '23514',
  null,
  'hash_version outside (1,2) is refused'
);

-- ---------------------------------------------------------------------------
-- 4–5. append_audit writes version 2, and it verifies.
-- ---------------------------------------------------------------------------
select public.append_audit(
  'f9100000-0000-0000-0000-00000000000a', 'user', 'f9000000-0000-0000-0000-000000000001',
  'POLICY_PUBLISHED', 'family', 'f9100000-0000-0000-0000-00000000000a',
  '{"revision": 1}'::jsonb);

select extensions.is(
  (select hash_version from public.audit_log
    where family_id = 'f9100000-0000-0000-0000-00000000000a'
    order by created_at desc, id desc limit 1),
  2::smallint,
  'append_audit writes version 2');

select extensions.is(
  (public.verify_audit_chain('f9100000-0000-0000-0000-00000000000a') ->> 'broken')::int,
  0,
  'a freshly written version-2 entry recomputes and links'
);

-- ---------------------------------------------------------------------------
-- 6–7. actor_type is inside the hash: the same row rewritten does not verify.
-- ---------------------------------------------------------------------------
-- Written into a second household because audit_log is append-only — the in-place edit the
-- finding describes is exactly what the trigger forbids. The row is hashed as 'parent' and
-- stored as 'device', which is the retarget: under the version-1 formula the two hashes are
-- identical and this row would verify.
with stamp as (select clock_timestamp() as ts)
insert into public.audit_log (
  family_id, actor_type, actor_id, action, target_type, target_id, detail,
  prev_hash, entry_hash, created_at, hash_version
)
select 'f9100000-0000-0000-0000-00000000000b', 'device',
       'f9000000-0000-0000-0000-000000000001', 'POLICY_PUBLISHED', 'family',
       'f9100000-0000-0000-0000-00000000000b', '{"revision": 1}'::jsonb,
       repeat('0', 64),
       encode(extensions.digest(
         'v2|' || repeat('0', 64)
         || '|user|f9000000-0000-0000-0000-000000000001|POLICY_PUBLISHED'
         || '|family|f9100000-0000-0000-0000-00000000000b|{"revision": 1}'
         || '|' || ts::text,
         'sha256'), 'hex'),
       ts, 2
from stamp;

select extensions.ok(
  (public.verify_audit_chain('f9100000-0000-0000-0000-00000000000b') ->> 'broken')::int = 1,
  'an entry rewritten from parent to device does not verify (actor_type is in the hash)'
);

select extensions.is(
  encode(extensions.digest(
    repeat('0', 64) || '|POLICY_PUBLISHED|f9000000-0000-0000-0000-000000000001'
    || '|f9100000-0000-0000-0000-00000000000b|{"revision": 1}'
    || '|' || (select created_at::text from public.audit_log
                where family_id = 'f9100000-0000-0000-0000-00000000000b'), 'sha256'), 'hex')
    = (select entry_hash from public.audit_log
        where family_id = 'f9100000-0000-0000-0000-00000000000b'),
  false,
  'the version-1 formula cannot produce the stored hash either: the version tag is load bearing'
);

-- ---------------------------------------------------------------------------
-- 8–9. A version-1 row still verifies with the historical formula.
-- ---------------------------------------------------------------------------
with stamp as (select clock_timestamp() as ts),
     head as (
       select head_hash from public.family_chain
        where family_id = 'f9100000-0000-0000-0000-00000000000a'
     )
insert into public.audit_log (
  family_id, actor_type, actor_id, action, target_type, target_id, detail,
  prev_hash, entry_hash, created_at, hash_version
)
select 'f9100000-0000-0000-0000-00000000000a', 'user', 'f9000000-0000-0000-0000-000000000001',
       'LEGACY_ENTRY', 'family', 'f9100000-0000-0000-0000-00000000000a', '{}'::jsonb,
       head.head_hash,
       encode(extensions.digest(
         head.head_hash || '|LEGACY_ENTRY|f9000000-0000-0000-0000-000000000001'
         || '|f9100000-0000-0000-0000-00000000000a|{}'
         || '|' || stamp.ts::text,
         'sha256'), 'hex'),
       stamp.ts, 1
from stamp, head;

select extensions.is(
  (public.verify_audit_chain('f9100000-0000-0000-0000-00000000000a') ->> 'broken')::int,
  0,
  'a version-1 row verifies with the formula it was written with'
);

select extensions.is(
  (public.verify_audit_chain('f9100000-0000-0000-0000-00000000000a') ->> 'entries')::int,
  2,
  'both versions are counted in the same chain'
);

-- ---------------------------------------------------------------------------
-- 10–11. Both formulas live in one chain, which is what a verifier has to cope with.
-- ---------------------------------------------------------------------------
-- The bundle's own export of the tag is asserted by `72` (it recomputes every exported entry
-- through the exported `hash_version`); this file proves the ledger really carries both.
select extensions.is(
  (select count(distinct hash_version)::int from public.audit_log
    where family_id = 'f9100000-0000-0000-0000-00000000000a'),
  2,
  'the household ledger holds one version-1 row and one version-2 row'
);

select extensions.ok(
  (select bool_and(hash_version in (1, 2)) from public.audit_log
    where family_id = 'f9100000-0000-0000-0000-00000000000a'),
  'and no writer can invent a third formula'
);

-- ---------------------------------------------------------------------------
-- 12–14. Retention is the server's anchor (R6-07).
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"f9000000-0000-0000-0000-000000000002","role":"authenticated","is_anonymous":true}';

-- Twenty days ago is inside the accept window (30 days) and outside the seven-day
-- retention, so an `observed_at`-anchored row would be born already expired.
select extensions.is(
  (public.rpc_ingest_events_v1(jsonb_build_array(jsonb_build_object(
     'event_id', 'f9300000-0000-0000-0000-000000000001',
     'event_type', 'APP_FOREGROUND_STARTED',
     'observed_at', (now() - interval '20 days'),
     'payload', jsonb_build_object('package_name', 'com.example.backdated')))) ->> 'accepted'),
  '1',
  'an event observed twenty days ago is still accepted'
);

-- device_events is Class D: no API role holds SELECT on it, so the assertions read
-- the stored row as the test owner and take back the device role for the next ingest.
reset role;

select extensions.ok(
  (select retention_expires_at > now() + interval '6 days'
     from public.device_events
    where event_id = 'f9300000-0000-0000-0000-000000000001'),
  'retention is anchored to the server clock, so a backdated event is not born expired'
);

select extensions.ok(
  (select retention_expires_at < now() + interval '8 days'
     from public.device_events
    where event_id = 'f9300000-0000-0000-0000-000000000001'),
  'and the parent''s seven-day choice is what the anchor is moved by'
);

set local role authenticated;
set local request.jwt.claims = '{"sub":"f9000000-0000-0000-0000-000000000002","role":"authenticated","is_anonymous":true}';

-- ---------------------------------------------------------------------------
-- 15–18. Skew is reported in the answer, and never invented as a row (R6-07).
-- ---------------------------------------------------------------------------
select extensions.is(
  (public.rpc_ingest_events_v1(jsonb_build_array(jsonb_build_object(
     'event_id', 'f9300000-0000-0000-0000-000000000002',
     'event_type', 'SCREEN_ON',
     'observed_at', (now() - interval '5 minutes'),
     'payload', '{}'::jsonb))) -> 'clock_skew' ->> 'behind'),
  '0',
  'a five-minute drift against a two-hour budget is silent'
);

select extensions.is(
  (public.rpc_ingest_events_v1(jsonb_build_array(jsonb_build_object(
     'event_id', 'f9300000-0000-0000-0000-000000000003',
     'event_type', 'SCREEN_OFF',
     'observed_at', (now() - interval '2 hours 30 minutes'),
     'payload', '{}'::jsonb))) -> 'clock_skew' ->> 'behind'),
  '1',
  'a batch two and a half hours behind the server says so in its answer'
);

-- The receipt is the answer, not a diary entry. A row per skewed batch would describe the
-- phone rather than the child, and a parent reading the diary would see a line that never
-- happened to anyone.
reset role;

select extensions.is(
  (select count(*)::int from public.device_events
    where device_id = 'f9200000-0000-0000-0000-00000000000a'
      and event_type = 'CLOCK_SKEW_DETECTED'),
  0,
  'a skewed batch writes no CLOCK_SKEW_DETECTED row into the diary'
);

select extensions.is(
  (select count(*)::int from public.device_events
    where device_id = 'f9200000-0000-0000-0000-00000000000a'),
  3,
  'and exactly the three offered events are stored: nothing is invented'
);

-- ---------------------------------------------------------------------------
-- 19. The configured budget is what decides silence.
-- ---------------------------------------------------------------------------
set local app.clock_skew_budget_seconds = '60';
set local role authenticated;
set local request.jwt.claims = '{"sub":"f9000000-0000-0000-0000-000000000002","role":"authenticated","is_anonymous":true}';

select extensions.is(
  (public.rpc_ingest_events_v1(jsonb_build_array(jsonb_build_object(
     'event_id', 'f9300000-0000-0000-0000-000000000004',
     'event_type', 'SCREEN_ON',
     'observed_at', (now() - interval '5 minutes'),
     'payload', '{}'::jsonb))) -> 'clock_skew' ->> 'behind'),
  '1',
  'a one-minute budget reports the same five-minute drift as skew'
);

select * from extensions.finish();
rollback;
