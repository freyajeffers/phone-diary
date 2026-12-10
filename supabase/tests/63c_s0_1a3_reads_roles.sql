-- 63c — Wave S0-1 A3: the allowlists, the Class D reads, and the worker roles
-- pgTAP: run with `npx supabase test db`
--
-- §1–§4 of the Wave S0-1 checklist. Three separate findings share one file because they
-- share one fixture family: a household whose policy may now ask for comms metadata, whose
-- diary may only be read through an audited reader, and whose database no longer holds the
-- service-role key the push flush used to post.
--
-- Every claim is asserted twice where it can be: once against the catalogue (the grant is
-- gone, the role cannot bypass RLS) and once behaviourally (the ingest stores the event, the
-- reader writes the entry, the worker function runs).
begin;

create extension if not exists pgtap with schema extensions;

grant usage on schema extensions to authenticated;
grant execute on all functions in schema extensions to authenticated;

-- ---------------------------------------------------------------------------
-- fixtures: two households, one device each, and a viewer
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('f1000000-0000-0000-0000-000000000001'),
  ('f1000000-0000-0000-0000-000000000002'),
  ('f1000000-0000-0000-0000-000000000003'),
  ('f1000000-0000-0000-0000-000000000004');

insert into public.users (id, display_name) values
  ('f1000000-0000-0000-0000-000000000001', 'Parent A'),
  ('f1000000-0000-0000-0000-000000000002', 'Phone A'),
  ('f1000000-0000-0000-0000-000000000003', 'Parent B'),
  ('f1000000-0000-0000-0000-000000000004', 'Viewer A');

insert into public.families (id, name, created_by, timezone) values
  ('f2000000-0000-0000-0000-00000000000a', 'House A', 'f1000000-0000-0000-0000-000000000001', 'UTC'),
  ('f2000000-0000-0000-0000-00000000000b', 'House B', 'f1000000-0000-0000-0000-000000000003', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('f2000000-0000-0000-0000-00000000000a', 'f1000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('f2000000-0000-0000-0000-00000000000a', 'f1000000-0000-0000-0000-000000000004', 'viewer', 'active'),
  ('f2000000-0000-0000-0000-00000000000b', 'f1000000-0000-0000-0000-000000000003', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state) values
  ('f3000000-0000-0000-0000-00000000000a', 'f2000000-0000-0000-0000-00000000000a',
   'f1000000-0000-0000-0000-000000000002', 'Phone A', 'key-a', 'fp-a', 'active'),
  ('f3000000-0000-0000-0000-00000000000b', 'f2000000-0000-0000-0000-00000000000b',
   null, 'Phone B', 'key-b', 'fp-b', 'active');

-- One conversation (two updates of the same notification key) and one location fix: the
-- diary reader groups the first, the home reader takes the last of the second.
--
-- The consent row is written directly because this file is about what the *reader* does;
-- without it the consent trigger strips the title and body and a text search would have
-- nothing to find.
insert into public.permission_consents (
  family_id, device_id, category, disclosure_version, enabled, source, granted_at)
values ('f2000000-0000-0000-0000-00000000000a', 'f3000000-0000-0000-0000-00000000000a',
        'notification_text', 1, true, 'settings', now());

insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  retention_expires_at, consent_category, payload) values
  ('f2000000-0000-0000-0000-00000000000a', 'f3000000-0000-0000-0000-00000000000a',
   'f4000000-0000-0000-0000-000000000001', 'NOTIFICATION_POSTED', now() - interval '10 minutes',
   now() - interval '10 minutes', now() + interval '7 days', 'notification_text',
   '{"package":"com.example.chat","notification_key":"mum","title":"Mum","text":"dinner at 7"}'::jsonb),
  ('f2000000-0000-0000-0000-00000000000a', 'f3000000-0000-0000-0000-00000000000a',
   'f4000000-0000-0000-0000-000000000002', 'NOTIFICATION_POSTED', now() - interval '9 minutes',
   now() - interval '9 minutes', now() + interval '7 days', 'notification_text',
   '{"package":"com.example.chat","notification_key":"mum","title":"Mum","text":"dinner at 7?"}'::jsonb),
  ('f2000000-0000-0000-0000-00000000000a', 'f3000000-0000-0000-0000-00000000000a',
   'f4000000-0000-0000-0000-000000000003', 'LOCATION_SAMPLE', now() - interval '5 minutes',
   now() - interval '5 minutes', now() + interval '7 days', null,
   '{"latitude":39.52,"longitude":-119.81,"accuracy_m":15,"precision":"coarse"}'::jsonb);

-- A published policy that asks for comms, which the server could not represent before this
-- migration: `policy_category_allowed('comms')` was false, so the portal refused the body.
insert into public.policies (id, family_id, device_id, created_by) values
  ('f6000000-0000-0000-0000-000000000001', 'f2000000-0000-0000-0000-00000000000a',
   'f3000000-0000-0000-0000-00000000000a', 'f1000000-0000-0000-0000-000000000001');

insert into public.policy_revisions (
  policy_id, family_id, device_id, revision, body, envelope, body_sha256, signature,
  signing_key_id, published_by)
values ('f6000000-0000-0000-0000-000000000001', 'f2000000-0000-0000-0000-00000000000a',
        'f3000000-0000-0000-0000-00000000000a', 1,
        '{"rules":{"collection":{"required":["comms"]}}}'::jsonb, '{}'::jsonb,
        repeat('e', 64), 'sig', 'test-key', 'f1000000-0000-0000-0000-000000000001');

select extensions.plan(64);

-- ---------------------------------------------------------------------------
-- §1 R10-04 — the allowlists accept the vocabulary the phone already speaks
-- ---------------------------------------------------------------------------
-- The ten event types, as one assertion: a list that grows must grow here or the assertion
-- says which of them the server drops.
select extensions.is(
  (select count(*)::int
   from unnest(array[
     'SMS_METADATA', 'SMS_TEXT', 'CALL_LOG', 'VOICE_CHECK_IN', 'CAMERA_CHECK_IN',
     'QUEUE_OVERFLOW', 'EMERGENCY_STOP_COLLECTION', 'QUEUE_QUARANTINED',
     'ADMIN_DEACTIVATE_REQUESTED', 'ADMIN_DEACTIVATED']) t
   where public.event_type_allowed(t)),
  10,
  'all ten event types the app emits are in the allowlist');

select extensions.is(
  public.event_type_allowed('NOT_A_REAL_EVENT'),
  false,
  'and the list is still closed');

-- The list being right is not the same as the trigger accepting them. `ADMIN_DEACTIVATED`
-- is the receipt a parent needs ("the admin permission was switched off"), and it was
-- refused at the table until now.
set local role authenticated;
set local request.jwt.claims =
  '{"sub":"f1000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.is(
  (public.rpc_ingest_events_v1(jsonb_build_array(jsonb_build_object(
     'event_id', 'f4000000-0000-0000-0000-000000000004',
     'event_type', 'ADMIN_DEACTIVATED',
     'observed_at', now() - interval '1 minute',
     'payload', jsonb_build_object('reason', 'parent_switched_off')))) ) ->> 'accepted',
  '1',
  'a device-admin receipt is accepted by the ingest, not dropped by the type trigger');

reset role;

select extensions.is(
  (select count(*)::int from public.device_events
    where device_id = 'f3000000-0000-0000-0000-00000000000a'
      and event_type = 'ADMIN_DEACTIVATED'),
  1,
  'and the receipt is on record');

select extensions.ok(
  public.policy_category_allowed('comms'),
  'comms is a category a policy may require');

select extensions.is(
  (select count(*)::int
   from unnest(array['sms_metadata', 'sms_text', 'call_log', 'screen_text', 'location_precise']) c
   where public.policy_category_allowed(c)),
  5,
  'and the narrower comms categories are named too');

-- The consent gate that closed the loop: `rpc_report_comms_metadata_v1` demands a consent
-- row for 'comms', and `rpc_record_consent_v1` refused to create one. Both halves now work
-- and the round trip below is the proof.
set local role authenticated;
set local request.jwt.claims =
  '{"sub":"f1000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.is(
  public.rpc_record_consent_v1('comms', true, 1, 'settings') ->> 'category',
  'comms',
  'the child can consent to comms metadata');

select extensions.is(
  (public.rpc_report_comms_metadata_v1(
     jsonb_build_array(jsonb_build_object(
       'kind', 'CALL_LIFECYCLE',
       'direction', 'incoming',
       'occurred_at', now() - interval '2 minutes',
       'duration_seconds', 42,
       'peer_hash', repeat('a', 64),
       -- No peer_hash_key: KB-S0-1B1 gives the phone a per-device label on its first row
       -- and refuses the old family-wide one, so the row is what registers the label.
       'meta', jsonb_build_object('sim', 'primary'))),
     'granted')) ->> 'accepted',
  '1',
  'and a comms row lands once the policy asks for it and the child agrees');

-- The consent list and the policy list are one list; a category that could be required but
-- never consented to is a collection gap that cannot close. This pins the coupling.
select extensions.throws_ok(
  $$ select public.rpc_record_consent_v1('contacts', true, 1, 'settings') $$,
  'PT400', 'VALIDATION_FAILED',
  'a category outside the policy allowlist is not consentable either');

reset role;

-- A bedtime is a window, and a window has a length. Both of these were accepted before:
-- 00:00–15:00 is a fifteen-hour "bedtime", and a focus lock that runs eleven hours is a
-- phone that does not come back.
set local role authenticated;
set local request.jwt.claims =
  '{"sub":"f1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.ok(
  jsonb_path_exists(
    public.rpc_validate_policy_v1(
      'f3000000-0000-0000-0000-00000000000a',
      '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},
        "device_owner":{"bedtime":{"start":"00:00","end":"15:00"}}}'::jsonb) -> 'issues',
    '$[*] ? (@.code == "WINDOW_TOO_LONG" && @.path == "device_owner.bedtime")'),
  'a fifteen-hour bedtime is refused');

select extensions.is(
  jsonb_path_exists(
    public.rpc_validate_policy_v1(
      'f3000000-0000-0000-0000-00000000000a',
      '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},
        "device_owner":{"bedtime":{"start":"22:00","end":"07:00"}}}'::jsonb) -> 'issues',
    '$[*] ? (@.code == "WINDOW_TOO_LONG")'),
  false,
  'a nine-hour bedtime that wraps midnight is a bedtime, not a violation');

select extensions.is(
  jsonb_path_exists(
    public.rpc_validate_policy_v1(
      'f3000000-0000-0000-0000-00000000000a',
      '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},
        "device_owner":{"bedtime":{"start":"20:00","end":"10:00"}}}'::jsonb) -> 'issues',
    '$[*] ? (@.code == "WINDOW_TOO_LONG")'),
  false,
  'fourteen hours is the ceiling itself, so it passes');

select extensions.ok(
  jsonb_path_exists(
    public.rpc_validate_policy_v1(
      'f3000000-0000-0000-0000-00000000000a',
      '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},
        "device_owner":{"focus_lock_task":{"enabled":true,
          "schedule":{"start":"08:00","end":"19:00"}}}}'::jsonb) -> 'issues',
    '$[*] ? (@.code == "WINDOW_TOO_LONG" && @.path == "device_owner.focus_lock_task.schedule")'),
  'an eleven-hour focus lock is refused');

select extensions.is(
  jsonb_path_exists(
    public.rpc_validate_policy_v1(
      'f3000000-0000-0000-0000-00000000000a',
      '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},
        "device_owner":{"focus_lock_task":{"enabled":true,
          "schedule":{"start":"08:00","end":"18:00"}}}}'::jsonb) -> 'issues',
    '$[*] ? (@.code == "WINDOW_TOO_LONG")'),
  false,
  'and ten hours is the ceiling itself');

select extensions.is(
  jsonb_path_exists(
    public.rpc_validate_policy_v1(
      'f3000000-0000-0000-0000-00000000000a',
      '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}],
         "collection":{"required":["comms","call_log","sms_text"]}}}'::jsonb) -> 'issues',
    '$[*] ? (@.code == "UNKNOWN_CATEGORY")'),
  false,
  'a policy may require comms and its sub-categories without an UNKNOWN_CATEGORY issue');

reset role;

-- ---------------------------------------------------------------------------
-- §2 R10-ADV8-03 — the five Class D tables have no API-role door
-- ---------------------------------------------------------------------------
select extensions.is(
  (select count(*)::int
   from unnest(array['device_events', 'archived_device_events', 'all_device_events',
                     'comms_metadata', 'context_snapshots']) t
   where has_table_privilege('authenticated', 'public.' || t, 'SELECT')),
  0,
  'authenticated holds SELECT on none of the five Class D tables');

select extensions.is(
  has_table_privilege('anon', 'public.device_events', 'SELECT'),
  false,
  'and anon never did');

-- The reader that replaced the diary SELECT: one entry, grouped, and one entry in the chain.
select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'f2000000-0000-0000-0000-00000000000a'
      and action = 'READ_SENSITIVE_DATA'
      and detail ->> 'category' = 'diary'),
  0,
  'no diary read is recorded before anybody reads the diary');

set local role authenticated;
set local request.jwt.claims =
  '{"sub":"f1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  jsonb_array_length(public.rpc_read_diary_v1('f3000000-0000-0000-0000-00000000000a')),
  1,
  'the diary reader returns one conversation for two notification updates');

select extensions.is(
  (public.rpc_read_diary_v1('f3000000-0000-0000-0000-00000000000a') -> 0 ->> 'updates')::int,
  2,
  'and it counts both updates');

reset role;

select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'f2000000-0000-0000-0000-00000000000a'
      and action = 'READ_SENSITIVE_DATA'
      and detail ->> 'category' = 'diary'),
  2,
  'each diary read appended exactly one entry, in the same transaction as the rows');

select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'f2000000-0000-0000-0000-00000000000a'
      and action = 'READ_SENSITIVE_DATA'
      and detail ? 'rows' and detail ? 'category' and not (detail ? 'payload')),
  2,
  'and the entry carries a row count and a category, never content');

-- The export is every event, and the read is recorded before it is returned.
set local role authenticated;
set local request.jwt.claims =
  '{"sub":"f1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  jsonb_array_length(public.rpc_read_export_v1('f3000000-0000-0000-0000-00000000000a')),
  4,
  'the export reader returns every event for the phone');

reset role;

select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'f2000000-0000-0000-0000-00000000000a'
      and action = 'READ_SENSITIVE_DATA'
      and detail ->> 'category' = 'export'),
  1,
  'and the export appended an entry named as an export');

-- Search reads the diary across both halves (live and archived) and logs as a diary read.
set local role authenticated;
set local request.jwt.claims =
  '{"sub":"f1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  (public.rpc_search_events_v2(
     'f3000000-0000-0000-0000-00000000000a', 'dinner') ->> 'total')::int,
  2,
  'search still answers over the diary');

reset role;

select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'f2000000-0000-0000-0000-00000000000a'
      and action = 'READ_SENSITIVE_DATA'
      and detail ->> 'category' = 'diary'),
  3,
  'and a search is a diary read, recorded as one');

-- "Is she home?" is a location read, and it was the only Class D read with no trace at all.
set local role authenticated;
set local request.jwt.claims =
  '{"sub":"f1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.ok(
  public.rpc_home_status_v1('f2000000-0000-0000-0000-00000000000a') ? 'devices',
  'the home reader answers for the household');

reset role;

select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'f2000000-0000-0000-0000-00000000000a'
      and action = 'READ_SENSITIVE_DATA'
      and detail ->> 'category' = 'location'),
  1,
  'and a home read is recorded as a location read');

-- The guard receipt is device state, not content: it must be readable without burying the
-- chain in one entry per page view.
set local role authenticated;
set local request.jwt.claims =
  '{"sub":"f1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'f2000000-0000-0000-0000-00000000000a'
      and action = 'READ_SENSITIVE_DATA'),
  5,
  'five sensitive reads so far: two diary, one search, one export, one location');

select extensions.is(
  public.rpc_latest_guard_event_v1('f3000000-0000-0000-0000-00000000000a') is null,
  true,
  'the guard reader answers "never reported" without inventing an event');

reset role;

select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'f2000000-0000-0000-0000-00000000000a'
      and action = 'READ_SENSITIVE_DATA'),
  5,
  'and reading device state did not add a sensitive-read entry');

-- No API role may write the mark itself, for the same reason it may not write the diary.
select extensions.is(
  has_function_privilege('authenticated',
    'public.pd_audit_sensitive_read(uuid, uuid, text, integer, integer)', 'EXECUTE'),
  false,
  'the entry writer is not callable by an API role');

select extensions.is(
  has_function_privilege('anon',
    'public.rpc_read_diary_v1(uuid, integer)', 'EXECUTE'),
  false,
  'a diary reader with no grant to anon, and no PUBLIC execute either');

-- The readers are gated like every other family RPC: a stranger is told nothing, and a
-- device is not a parent.
set local role authenticated;
set local request.jwt.claims =
  '{"sub":"f1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.throws_ok(
  $$ select public.rpc_read_diary_v1('f3000000-0000-0000-0000-00000000000a') $$,
  'PT404', 'NOT_FOUND',
  'another household''s parent cannot read this diary');

select extensions.throws_ok(
  $$ select public.rpc_read_export_v1('f3000000-0000-0000-0000-00000000000a') $$,
  'PT404', 'NOT_FOUND',
  'or export it');

set local request.jwt.claims =
  '{"sub":"f1000000-0000-0000-0000-000000000004","role":"authenticated"}';

select extensions.throws_ok(
  $$ select public.rpc_read_diary_v1('f3000000-0000-0000-0000-00000000000a') $$,
  'PT403', 'FORBIDDEN',
  'and a viewer in the family is not a parent');

reset role;

-- The old digest name survives as an alias. It must not be an unaudited second door.
select extensions.is(
  has_function_privilege('authenticated',
    'public.rpc_notification_digest_v1(uuid, integer)', 'EXECUTE'),
  false,
  'the old digest name is not callable by an API role any more');

select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'f2000000-0000-0000-0000-00000000000a'
      and action = 'READ_SENSITIVE_DATA'),
  5,
  'five sensitive reads before the alias is tried');

set local role service_role;
set local request.jwt.claims =
  '{"sub":"f1000000-0000-0000-0000-000000000001","role":"service_role"}';

select extensions.is(
  jsonb_array_length(public.rpc_notification_digest_v1('f3000000-0000-0000-0000-00000000000a')),
  1,
  'the alias still answers a background caller');

reset role;

select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'f2000000-0000-0000-0000-00000000000a'
      and action = 'READ_SENSITIVE_DATA'),
  6,
  'and the alias is audited too, because it delegates rather than reimplementing the read');

-- ---------------------------------------------------------------------------
-- §3 R10-A6-06 — the workers cannot see around a policy, and the key is gone
-- ---------------------------------------------------------------------------
select extensions.is(
  (select count(*)::int
   from pg_roles
   where rolname in ('pd_push_worker', 'pd_embed_worker')
     and rolbypassrls = false),
  2,
  'both worker roles exist and neither may bypass row-level security');

select extensions.is(
  (select count(*)::int
   from unnest(array['pd_push_worker', 'pd_embed_worker']) r
   where has_table_privilege(r, 'public.device_events', 'SELECT')),
  0,
  'neither worker can read the diary table');

select extensions.ok(
  has_function_privilege('pd_push_worker', 'public.job_push_due_v1()', 'EXECUTE'),
  'the push worker can ask what is due');

select extensions.ok(
  has_function_privilege('pd_push_worker',
    'public.job_push_outcome_v1(uuid, boolean, text)', 'EXECUTE'),
  'and record the outcome');

select extensions.is(
  has_function_privilege('pd_push_worker',
    'public.job_unembedded_events_v1(integer)', 'EXECUTE'),
  false,
  'but not the embedder''s job');

select extensions.ok(
  has_function_privilege('pd_embed_worker',
    'public.job_unembedded_events_v1(integer)', 'EXECUTE'),
  'the embed worker can find text to embed');

select extensions.ok(
  has_function_privilege('pd_embed_worker',
    'public.job_set_event_embedding_v1(uuid, vector)', 'EXECUTE'),
  'and store the vector');

select extensions.is(
  has_function_privilege('pd_embed_worker', 'public.job_push_due_v1()', 'EXECUTE'),
  false,
  'but not the pusher''s job');

-- The flush is a tombstone whose body cannot reach a secret or the network.
select extensions.is(
  (select p.prosrc ~ '(vault\.|net\.http)'
   from pg_proc p join pg_namespace n on n.oid = p.pronamespace
   where n.nspname = 'public' and p.proname = 'job_flush_push_v1'),
  false,
  'the in-database flush names neither Vault nor pg_net');

select extensions.is(
  public.job_flush_push_v1() ->> 'skipped',
  'moved_to_host',
  'and says where the work went');

select extensions.is(
  (select count(*)::int from public.job_runs where job = 'flush_push'),
  0,
  'no job row monitors a job that no longer runs here');

-- Platform-only assertions: `vault` and `cron` exist on Supabase and not in a bare Postgres
-- used for a migration check, so they are skipped with a stated reason rather than failing.
select (to_regclass('vault.secrets') is not null) as pd_has_vault \gset

\if :pd_has_vault
select extensions.is(
  (select count(*)::int from vault.secrets
    where name in ('pd_service_role_key', 'pd_functions_url')),
  0,
  'Vault holds no service-role key and no functions URL');
\else
select extensions.skip('no vault schema here; the purge is proved on the platform', 1);
\endif

select (exists (select 1 from pg_roles where rolname = 'pg_read_all_data')) as pd_has_readall \gset

\if :pd_has_readall
select extensions.is(
  pg_has_role('backup_reader', 'pg_read_all_data', 'MEMBER'),
  false,
  'backup_reader is not a member of the blanket read role');
\else
select extensions.skip('pg_read_all_data does not exist in this cluster', 1);
\endif

select extensions.is(
  (select rolbypassrls from pg_roles where rolname = 'backup_reader'),
  true,
  'backup_reader keeps BYPASSRLS, because a dump that honours RLS is not a backup');

\if :pd_has_vault
select extensions.is(
  has_table_privilege('backup_reader', 'vault.secrets', 'SELECT'),
  false,
  'and it cannot read the secrets table');
\else
select extensions.skip('no vault schema here; the grant is asserted on the platform', 1);
\endif

-- ---------------------------------------------------------------------------
-- §2b — the readers that were already there are audited too
-- ---------------------------------------------------------------------------
-- Closing five tables does not close the four older `SECURITY DEFINER` readers that hand a
-- parent the same content: the coordinate, the context snapshot, the activity feed and the
-- superseded search. Each is called here and each must leave exactly one entry.
set local role authenticated;
set local request.jwt.claims =
  '{"sub":"f1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  round((public.rpc_latest_location_v1('f3000000-0000-0000-0000-00000000000a')
         ->> 'latitude')::numeric, 2),
  39.52,
  'the single-device location reader still answers with the last fix');

select extensions.is(
  jsonb_array_length(public.rpc_activity_v1('f3000000-0000-0000-0000-00000000000a')),
  2,
  'the activity feed returns the phone''s events');

select extensions.is(
  public.rpc_latest_context_snapshot_v1('f3000000-0000-0000-0000-00000000000a') ->> 'available',
  'false',
  'and the context reader answers "nothing captured" without inventing a snapshot');

select extensions.is(
  (public.rpc_search_events_v1(
     'f3000000-0000-0000-0000-00000000000a', 'dinner') ->> 'total')::int,
  2,
  'the superseded search still answers the same rows as its successor');

reset role;

select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'f2000000-0000-0000-0000-00000000000a'
      and action = 'READ_SENSITIVE_DATA'
      and detail ->> 'category' = 'location'),
  2,
  'a single-device coordinate read is a location read, recorded like the household one');

select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'f2000000-0000-0000-0000-00000000000a'
      and action = 'READ_SENSITIVE_DATA'
      and detail ->> 'category' = 'diary'
      and (detail ->> 'rows')::int = 2),
  3,
  'the audited search, the activity feed and the superseded search each logged two rows');

select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'f2000000-0000-0000-0000-00000000000a'
      and action = 'READ_SENSITIVE_DATA'
      and detail ->> 'category' = 'diary'
      and (detail ->> 'rows')::int = 0),
  1,
  'and an empty context read is logged as one, with a row count of zero');

select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'f2000000-0000-0000-0000-00000000000a'
      and action = 'READ_SENSITIVE_DATA'),
  10,
  'ten sensitive reads in all, every one of them through a reader');

select extensions.is(
  (select count(*)::int
   from pg_proc p join pg_namespace n on n.oid = p.pronamespace
   where n.nspname = 'public'
     and p.proname in ('rpc_read_diary_v1', 'rpc_read_export_v1', 'rpc_latest_guard_event_v1',
                       'rpc_latest_location_v1', 'rpc_latest_context_snapshot_v1',
                       'rpc_activity_v1', 'rpc_search_events_v1', 'rpc_search_events_v2',
                       'rpc_home_status_v1', 'rpc_log_sensitive_read_v1')
     and has_function_privilege('public', p.oid, 'EXECUTE')),
  0,
  'none of the audited readers has a PUBLIC execute grant');

select * from extensions.finish();

rollback;
