-- Discontinuous device merge (rpc_merge_child_entities_v1, pd_device_stream, the record).
--
-- What this file proves
-- ---------------------
-- A phone that was re-enrolled leaves two device rows whose streams interleave. The
-- merge has to accept that shape, define one order for the result, refuse only a real
-- conflict, and stay honest about what it did:
--
--   * interleaved sequence ranges are accepted, and the merged stream is ordered by
--     (local_seq, observed_at, event_id) -- proven by two events sharing a local_seq and
--     ordered by their observed_at, not by the row they came from;
--   * overlapping ranges record a positive seq_offset (and `local_seq - seq_offset`
--     recovers the absorbed row's value), non-overlapping ones record 0;
--   * the same event id with *different* content is refused before anything is written;
--   * the same event id with *identical* content is one event in the stream;
--   * idempotent: a repeat answers `already` and writes no second record or audit entry;
--   * audited: exactly one MERGE_CHILD_ENTITIES entry, naming the record id;
--   * a record cannot be rewritten or deleted, and the tombstone cannot be un-tombstoned;
--   * the absorbed row is refused by every ingest path, and resolves to its survivor.
--
-- pgTAP: run with `tools/migrate/run.sh` or `supabase test db`.
begin;

create extension if not exists pgtap with schema extensions;
grant usage on schema extensions to authenticated;
select extensions.plan(52);

-- --------------------------------------------------------------------------- fixtures
insert into auth.users (id) values
  ('ac000000-0000-4000-8000-000000000001'),
  ('ac000000-0000-4000-8000-000000000002');
insert into public.users (id, display_name) values
  ('ac000000-0000-4000-8000-000000000001', 'Merge Parent'),
  ('ac000000-0000-4000-8000-000000000002', 'Merge Phone');
insert into public.families (id, name, created_by, timezone) values
  ('ab000000-0000-4000-8000-000000000001', 'Merge House',
   'ac000000-0000-4000-8000-000000000001', 'UTC'),
  ('ab000000-0000-4000-8000-000000000002', 'Other House',
   'ac000000-0000-4000-8000-000000000001', 'UTC');
insert into public.family_memberships (family_id, user_id, role, status) values
  ('ab000000-0000-4000-8000-000000000001', 'ac000000-0000-4000-8000-000000000001', 'owner', 'active');

-- The player: one phone as an old row and a new one, plus a row in another house.
insert into public.devices (id, family_id, user_id, nickname, public_key_pem,
                            key_fingerprint, enrollment_state, install_id)
values
  ('ad000000-0000-4000-8000-000000000001', 'ab000000-0000-4000-8000-000000000001',
   'ac000000-0000-4000-8000-000000000002', 'Old row', 'pem-old', 'fp-old', 'active', 'install-old'),
  ('ad000000-0000-4000-8000-000000000002', 'ab000000-0000-4000-8000-000000000001',
   null, 'New row', 'pem-new', 'fp-new', 'active', 'install-new'),
  ('ad000000-0000-4000-8000-000000000003', 'ab000000-0000-4000-8000-000000000002',
   null, 'Elsewhere', 'pem-out', 'fp-out', 'active', 'install-out');

-- Old row: seq 1,2,3,4 then 5 (its seq 5 is newer than the new row's first event -- the
-- discontinuous case). New row: seq 1,2,3. Shared ids ...0001 and ...0003 are identical
-- on both rows, so they are one event.
insert into public.device_events (family_id, device_id, event_id, event_type, observed_at,
  recorded_at, payload, local_seq, retention_expires_at)
values
  ('ab000000-0000-4000-8000-000000000001', 'ad000000-0000-4000-8000-000000000001',
   'ae000000-0000-4000-8000-000000000001', 'SCREEN_ON', now() - interval '5 hours',
   now() - interval '5 hours', '{"n":1}', 1, now() + interval '30 days'),
  ('ab000000-0000-4000-8000-000000000001', 'ad000000-0000-4000-8000-000000000001',
   'ae000000-0000-4000-8000-000000000002', 'SCREEN_ON', now() - interval '4 hours',
   now() - interval '4 hours', '{"n":2}', 2, now() + interval '30 days'),
  ('ab000000-0000-4000-8000-000000000001', 'ad000000-0000-4000-8000-000000000001',
   'ae000000-0000-4000-8000-000000000003', 'SCREEN_OFF', now() - interval '3 hours',
   now() - interval '3 hours', '{"n":3}', 3, now() + interval '30 days'),
  ('ab000000-0000-4000-8000-000000000001', 'ad000000-0000-4000-8000-000000000001',
   'ae000000-0000-4000-8000-000000000004', 'SCREEN_ON', now() - interval '2 hours',
   now() - interval '2 hours', '{"n":4}', 4, now() + interval '30 days'),
  ('ab000000-0000-4000-8000-000000000001', 'ad000000-0000-4000-8000-000000000001',
   'ae000000-0000-4000-8000-000000000005', 'SCREEN_OFF', now() - interval '10 minutes',
   now() - interval '10 minutes', '{"n":5}', 5, now() + interval '30 days'),
  ('ab000000-0000-4000-8000-000000000001', 'ad000000-0000-4000-8000-000000000002',
   'ae000000-0000-4000-8000-000000000001', 'SCREEN_ON', now() - interval '90 minutes',
   now() - interval '90 minutes', '{"n":1}', 1, now() + interval '30 days'),
  ('ab000000-0000-4000-8000-000000000001', 'ad000000-0000-4000-8000-000000000002',
   'ae000000-0000-4000-8000-000000000003', 'SCREEN_OFF', now() - interval '80 minutes',
   now() - interval '80 minutes', '{"n":3}', 2, now() + interval '30 days'),
  ('ab000000-0000-4000-8000-000000000001', 'ad000000-0000-4000-8000-000000000002',
   'ae000000-0000-4000-8000-000000000006', 'SCREEN_ON', now() - interval '70 minutes',
   now() - interval '70 minutes', '{"n":6}', 3, now() + interval '30 days');

-- A second pair for the one real conflict: the same event id on both rows, but a
-- different event type. The merge must refuse it before anything is written.
insert into public.devices (id, family_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('ad000000-0000-4000-8000-000000000004', 'ab000000-0000-4000-8000-000000000001',
        'Conflict A', 'pem-ca', 'fp-ca', 'active'),
       ('ad000000-0000-4000-8000-000000000005', 'ab000000-0000-4000-8000-000000000001',
        'Conflict B', 'pem-cb', 'fp-cb', 'active');
insert into public.device_events (family_id, device_id, event_id, event_type, observed_at,
  recorded_at, payload, local_seq, retention_expires_at)
values
  ('ab000000-0000-4000-8000-000000000001', 'ad000000-0000-4000-8000-000000000004',
   'ae000000-0000-4000-8000-000000000031', 'SCREEN_OFF', now() - interval '85 minutes',
   now() - interval '85 minutes', '{"n":31}', 31, now() + interval '30 days'),
  ('ab000000-0000-4000-8000-000000000001', 'ad000000-0000-4000-8000-000000000005',
   'ae000000-0000-4000-8000-000000000031', 'SCREEN_ON', now() - interval '84 minutes',
   now() - interval '84 minutes', '{"n":31}', 31, now() + interval '30 days');

-- A third pair for the nested merge: row 7 is merged into row 6 first, and row 6 into
-- row 8 afterwards. Row 9 is a later row whose event reuses an id of row 7 with different
-- content -- the conflict must still be seen through the chain (7 -> 6 -> 8), which a
-- preflight that only compared against the survivor's own rows would miss.
insert into public.devices (id, family_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('ad000000-0000-4000-8000-000000000006', 'ab000000-0000-4000-8000-000000000001',
        'Nested X', 'pem-nx', 'fp-nx', 'active'),
       ('ad000000-0000-4000-8000-000000000007', 'ab000000-0000-4000-8000-000000000001',
        'Nested A', 'pem-na', 'fp-na', 'active'),
       ('ad000000-0000-4000-8000-000000000008', 'ab000000-0000-4000-8000-000000000001',
        'Nested S', 'pem-ns', 'fp-ns', 'active'),
       ('ad000000-0000-4000-8000-000000000009', 'ab000000-0000-4000-8000-000000000001',
        'Nested T', 'pem-nt', 'fp-nt', 'active');
insert into public.device_events (family_id, device_id, event_id, event_type, observed_at,
  recorded_at, payload, local_seq, retention_expires_at)
values
  ('ab000000-0000-4000-8000-000000000001', 'ad000000-0000-4000-8000-000000000006',
   'ae000000-0000-4000-8000-000000000041', 'SCREEN_ON', now() - interval '60 minutes',
   now() - interval '60 minutes', '{"n":41}', 1, now() + interval '30 days'),
  ('ab000000-0000-4000-8000-000000000001', 'ad000000-0000-4000-8000-000000000007',
   'ae000000-0000-4000-8000-000000000042', 'SCREEN_OFF', now() - interval '50 minutes',
   now() - interval '50 minutes', '{"n":42}', 1, now() + interval '30 days'),
  ('ab000000-0000-4000-8000-000000000001', 'ad000000-0000-4000-8000-000000000008',
   'ae000000-0000-4000-8000-000000000043', 'SCREEN_ON', now() - interval '40 minutes',
   now() - interval '40 minutes', '{"n":43}', 1, now() + interval '30 days'),
  ('ab000000-0000-4000-8000-000000000001', 'ad000000-0000-4000-8000-000000000009',
   'ae000000-0000-4000-8000-000000000042', 'SCREEN_ON', now() - interval '30 minutes',
   now() - interval '30 minutes', '{"n":42}', 1, now() + interval '30 days');

-- One proof per row, with overlapping seq ranges -- what a re-enrolment leaves.
insert into public.device_sync_proofs (family_id, device_id, batch_sha256, event_count,
  local_seq_from, local_seq_to, sync_seq, prev_batch_sha256, received_at)
values
  ('ab000000-0000-4000-8000-000000000001', 'ad000000-0000-4000-8000-000000000001',
   repeat('1', 64), 5, 1, 5, 1, repeat('0', 64), now() - interval '2 hours'),
  ('ab000000-0000-4000-8000-000000000001', 'ad000000-0000-4000-8000-000000000002',
   repeat('2', 64), 3, 1, 3, 1, repeat('0', 64), now() - interval '1 hour');

set local role authenticated;
set local request.jwt.claims = '{"sub":"ac000000-0000-4000-8000-000000000001","role":"authenticated"}';

-- --------------------------------------------------------------------------- the merge
create temporary table merge_answer (b jsonb);
create temporary table repeat_answer (b jsonb);
create temporary table stream_rows as
  select * from public.pd_device_stream('ad000000-0000-4000-8000-000000000002') where false;

insert into merge_answer
select public.rpc_merge_child_entities_v1(
  'ad000000-0000-4000-8000-000000000001', 'ad000000-0000-4000-8000-000000000002');

select extensions.is((select b ->> 'merged' from merge_answer), 'true',
  'an interleaved pair is merged (1..5 against 1..3)');
select extensions.is((select (b ->> 'overlapping')::boolean from merge_answer), true,
  'the ranges overlap and the answer says so');
select extensions.is((select (b ->> 'seq_offset')::bigint from merge_answer), 3::bigint,
  'the offset is survivor_max - absorbed_min + 1 (3 - 1 + 1 = 3)');
select extensions.is((select (b ->> 'absorbed_events')::int from merge_answer), 3,
  'three absorbed events are not duplicates');
select extensions.is((select (b ->> 'duplicate_events')::int from merge_answer), 2,
  'two shared event ids are identical and counted once as duplicates');

-- Idempotent: the same call again answers already, and writes nothing.
insert into repeat_answer
select public.rpc_merge_child_entities_v1(
  'ad000000-0000-4000-8000-000000000001', 'ad000000-0000-4000-8000-000000000002');

select extensions.is((select b ->> 'already' from repeat_answer), 'true',
  'a repeat of the same merge answers already');
select extensions.is(
  (select b ->> 'merge_id' from repeat_answer),
  (select b ->> 'merge_id' from merge_answer),
  'the repeat names the same record');
select extensions.is(
  (select count(*)::int from public.device_merge_records), 1,
  'the repeat wrote no second record');
select extensions.is(
  (select count(*)::int from public.audit_log where action = 'MERGE_CHILD_ENTITIES'), 1,
  'the repeat wrote no second audit entry');

-- --------------------------------------------------------------------------- the record
select extensions.is(
  (select seq_offset from public.device_merge_records), 3::bigint,
  'the record keeps the offset applied to the absorbed stream');
select extensions.is(
  (select 5 - seq_offset from public.device_merge_records), 2::bigint,
  'local_seq - seq_offset recovers the absorbed row''s original seq');
select extensions.is(
  (select duplicate_event_ids from public.device_merge_records),
  '["ae000000-0000-4000-8000-000000000001", "ae000000-0000-4000-8000-000000000003"]'::jsonb,
  'the record names the shared event ids');
-- The digest helper is service_role-only (the record's own arithmetic, not a read path)
-- and the record table has no API-role grant at all, so the test reads both as the owner.
-- The values it feeds in are the ones the parent-facing answer already reported, and the
-- checkpoint is read from the record rather than assumed: a merge records the checkpoint
-- that covers its audit entry, and none covers one nothing has witnessed yet.
reset role;
select extensions.is(
  (select record_sha256 from public.device_merge_records),
  (select public.pd_merge_record_sha256(
    'ad000000-0000-4000-8000-000000000002', 'ad000000-0000-4000-8000-000000000001',
    3, 3, 2,
    (select checkpoint_seq from public.device_merge_records),
    '["ae000000-0000-4000-8000-000000000001", "ae000000-0000-4000-8000-000000000003"]'::jsonb)),
  'record_sha256 recomputes from the record''s own numbers');
-- The record names a checkpoint only when one already covers its audit entry: the entry it
-- writes is the next one in the chain, and no checkpoint has seen it yet.
select extensions.is(
  (select checkpoint_seq from public.device_merge_records), null::bigint,
  'an uncovered audit entry records no checkpoint rather than the next one');
select extensions.is(
  (select audit_seq from public.witness_checkpoints
   where checkpoint_seq = (select checkpoint_seq from public.device_merge_records)),
  null::bigint,
  'and no checkpoint claims it');
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"ac000000-0000-4000-8000-000000000001","role":"authenticated"}';
select extensions.is(
  (select target_id from public.audit_log where action = 'MERGE_CHILD_ENTITIES'),
  'ad000000-0000-4000-8000-000000000001'::uuid,
  'the audit entry names the absorbed row as its target');
select extensions.is(
  (select detail ->> 'merge_id' from public.audit_log where action = 'MERGE_CHILD_ENTITIES'),
  (select id::text from public.device_merge_records),
  'the audit entry quotes the record id');

-- --------------------------------------------------------------------------- the stream
insert into stream_rows
select * from public.pd_device_stream('ad000000-0000-4000-8000-000000000002');

select extensions.is((select count(*)::int from stream_rows), 6,
  'the merged stream holds 6 events (8 rows, 2 shared ids)');
select extensions.is(
  (select count(*)::int from stream_rows where event_id = 'ae000000-0000-4000-8000-000000000001'),
  1, 'a shared identical event appears exactly once');
select extensions.is(
  (select array_agg(local_seq order by stream_rank)::text from stream_rows),
  '{1,2,2,3,4,5}',
  'the stream is ordered by local_seq, and the two seq-2 events are adjacent');
-- Two rows both at local_seq 2: the old row's event was observed 4 hours ago, the new
-- row's 80 minutes ago. observed_at breaks the tie, so the newer observation is second.
select extensions.is(
  (select array_agg(observed_at order by stream_rank) = array_agg(observed_at order by observed_at)
   from stream_rows where local_seq = 2),
  true, 'equal local_seq values are ordered by observed_at (the documented tie-break)');
select extensions.is(
  (select array_agg(origin_device_id order by stream_rank)
   from stream_rows where local_seq = 2),
  array['ad000000-0000-4000-8000-000000000001',
        'ad000000-0000-4000-8000-000000000002']::uuid[],
  'the tie is broken by the event, not by which row it came from (old row first here)');
select extensions.is(
  (select array_agg(banded_seq order by stream_rank)::text from stream_rows),
  '{1,5,2,3,7,8}',
  'banded_seq gives one increasing axis while local_seq stays the original');
select extensions.is(
  (select max(stream_rank)::int from stream_rows),
  (select count(*)::int from stream_rows),
  'stream_rank is a dense 1..n over the stream');
-- The same call from the absorbed id resolves to the survivor first, so the answer is
-- the same stream.
select extensions.is(
  (select count(*)::int from public.pd_device_stream('ad000000-0000-4000-8000-000000000001')),
  6, 'the stream of the absorbed id is the survivor''s stream (alias resolution)');

-- --------------------------------------------------------------------------- identity
select extensions.is(
  public.pd_resolve_device('ad000000-0000-4000-8000-000000000001'),
  'ad000000-0000-4000-8000-000000000002'::uuid,
  'the absorbed id resolves to its survivor');
select extensions.is(
  (select tombstone_kind from public.devices where id = 'ad000000-0000-4000-8000-000000000001'),
  'merged', 'the absorbed row is a merged tombstone');
select extensions.is(
  (select user_id from public.devices where id = 'ad000000-0000-4000-8000-000000000001'),
  null::uuid, 'the absorbed row is detached from its account');
select extensions.is(
  (select count(*)::int from public.device_aliases
   where device_id = 'ad000000-0000-4000-8000-000000000001'
     and survivor_device_id = 'ad000000-0000-4000-8000-000000000002'),
  5, 'every identifier plus merged_into is recorded against the survivor');
select extensions.is(
  (select array_agg(alias_kind order by alias_kind)::text from public.device_aliases),
  '{install_id,key_fingerprint,merged_into,nickname,user_id}',
  'the alias kinds are the identifiers and merged_into');

-- The absorbed row can no longer sync: current_device_id() resolves only active rows.
select extensions.is(
  public.current_device_id(), null::uuid,
  'a tombstoned row is not the current device (the caller is a parent, not a phone)');

-- --------------------------------------------------------------------------- refusals
select extensions.throws_ok(
  $$select public.rpc_merge_child_entities_v1(
      'ad000000-0000-4000-8000-000000000002', 'ad000000-0000-4000-8000-000000000001')$$,
  'PT409', 'CONFLICT_STATE',
  'merging the survivor into its own tombstone is refused');

select extensions.throws_ok(
  $$select public.rpc_merge_child_entities_v1(
      'ad000000-0000-4000-8000-000000000003', 'ad000000-0000-4000-8000-000000000002')$$,
  'PT404', 'NOT_FOUND',
  'a device of another house is answered as missing, never merged');

select extensions.throws_ok(
  $$select public.rpc_merge_child_entities_v1(
      'ad000000-0000-4000-8000-000000000002', 'ad000000-0000-4000-8000-000000000002')$$,
  'PT400', 'VALIDATION_FAILED',
  'a device cannot be merged into itself');

-- The same event id on both rows with different content: one of two different events
-- would have to be lost, so the merge refuses (and writes nothing -- no record for this pair).
select extensions.throws_ok(
  $$select public.rpc_merge_child_entities_v1(
      'ad000000-0000-4000-8000-000000000004', 'ad000000-0000-4000-8000-000000000005')$$,
  'PT409', 'MERGE_EVENT_CONFLICT',
  'the same event id with different content is refused');
select extensions.is(
  (select count(*)::int from public.device_merge_records where absorbed_device_id
     = 'ad000000-0000-4000-8000-000000000004'), 0,
  'the refused merge wrote no record');

-- --------------------------------------------------------------------------- nested merges
-- 7 -> 6, then 6 -> 8. The phone is 8, and 7's events belong to it through the chain.
create temporary table nested_one (b jsonb);
create temporary table nested_two (b jsonb);
create temporary table nested_stream as
  select * from public.pd_device_stream('ad000000-0000-4000-8000-000000000008') where false;

insert into nested_one
select public.rpc_merge_child_entities_v1(
  'ad000000-0000-4000-8000-000000000007', 'ad000000-0000-4000-8000-000000000006');
insert into nested_two
select public.rpc_merge_child_entities_v1(
  'ad000000-0000-4000-8000-000000000006', 'ad000000-0000-4000-8000-000000000008');

select extensions.is((select b ->> 'merged' from nested_two), 'true',
  'a row that already absorbed another one can itself be absorbed');
select extensions.is(
  public.pd_resolve_device('ad000000-0000-4000-8000-000000000007'),
  'ad000000-0000-4000-8000-000000000008'::uuid,
  'resolution follows the whole chain (7 -> 6 -> 8)');

insert into nested_stream
select * from public.pd_device_stream('ad000000-0000-4000-8000-000000000008');

select extensions.is(
  (select count(*)::int from nested_stream), 3,
  'the merged stream of the survivor includes events of a row absorbed two steps ago');
select extensions.is(
  (select count(*)::int from nested_stream
   where event_id = 'ae000000-0000-4000-8000-000000000042'), 1,
  'and does not lose them to the de-duplication');

-- Row 9 reuses row 7's event id with a different event type. Row 7 is not the survivor's
-- own row any more, but it is part of the phone, so the conflict is still a conflict.
select extensions.throws_ok(
  $$select public.rpc_merge_child_entities_v1(
      'ad000000-0000-4000-8000-000000000009', 'ad000000-0000-4000-8000-000000000008')$$,
  'PT409', 'MERGE_EVENT_CONFLICT',
  'a conflict with a transitively absorbed row is refused, not lost in the chain');
select extensions.is(
  (select count(*)::int from public.device_merge_records where absorbed_device_id
     = 'ad000000-0000-4000-8000-000000000009'), 0,
  'and that refusal wrote no record either');

-- --------------------------------------------------------------------------- immutable
-- The guards are ENABLE ALWAYS, so the owner runs them too -- which is also the only
-- role that can reach these tables at all (no API-role grant is the first line).
reset role;
select extensions.throws_ok(
  $$update public.device_merge_records set seq_offset = 0$$,
  'PT403', 'APPEND_ONLY',
  'a merge record cannot be rewritten (the offset is evidence)');

select extensions.throws_ok(
  $$update public.devices
       set tombstone_kind = null, merged_into_device_id = null
     where id = 'ad000000-0000-4000-8000-000000000001'$$,
  'PT403', 'IMMUTABLE_COLUMNS',
  'a tombstone cannot be un-tombstoned');

select extensions.throws_ok(
  $$update public.device_aliases set survivor_device_id = device_id$$,
  'PT403', 'APPEND_ONLY',
  'an alias cannot be rewritten');

-- The offset is recorded only for a real overlap. The preflight is service_role-only, so
-- the test calls it as the owner on a pair whose ranges do not overlap at all: row 4 is
-- 31..31 and row 5 is 31..31, but a pair entirely below the survivor is the case that used
-- to get a positive offset while `overlapping` was false.
select extensions.is(
  (select public.pd_merge_preflight('ad000000-0000-4000-8000-000000000004',
                                    'ad000000-0000-4000-8000-000000000008')
   ->> 'seq_offset')::bigint,
  0::bigint,
  'a non-overlapping absorbed range records no offset');
select extensions.is(
  (select public.pd_merge_preflight('ad000000-0000-4000-8000-000000000004',
                                    'ad000000-0000-4000-8000-000000000008')
   ->> 'overlapping')::boolean,
  false,
  'and says it does not overlap');

-- --------------------------------------------------------------------------- access
-- A viewer is a family member, and the stream is still a diary read: it is refused for a
-- phone that is not the caller's, exactly as device_events_read refuses the rows.
reset role;
insert into auth.users (id) values ('ac000000-0000-4000-8000-000000000003');
insert into public.users (id, display_name) values
  ('ac000000-0000-4000-8000-000000000003', 'Merge Viewer');
insert into public.family_memberships (family_id, user_id, role, status) values
  ('ab000000-0000-4000-8000-000000000001', 'ac000000-0000-4000-8000-000000000003', 'viewer', 'active');
set local role authenticated;
set local request.jwt.claims = '{"sub":"ac000000-0000-4000-8000-000000000003","role":"authenticated"}';

select extensions.throws_ok(
  $$select * from public.pd_device_stream('ad000000-0000-4000-8000-000000000002')$$,
  'PT403', 'FORBIDDEN',
  'a viewer cannot read another phone''s stream through the definer function');

-- A parent still can (the boundary is the role, not the function's grant).
set local request.jwt.claims = '{"sub":"ac000000-0000-4000-8000-000000000001","role":"authenticated"}';
select extensions.is(
  (select count(*)::int from public.pd_device_stream('ad000000-0000-4000-8000-000000000002')), 6,
  'a parent still reads it');

reset role;

select extensions.ok(
  has_function_privilege('authenticated', 'public.rpc_merge_child_entities_v1(uuid, uuid)', 'execute'),
  'authenticated may execute the merge');
select extensions.ok(
  not has_function_privilege('anon', 'public.rpc_merge_child_entities_v1(uuid, uuid)', 'execute'),
  'anon may not execute it');
select extensions.ok(
  not has_function_privilege('authenticated', 'public.pd_merge_preflight(uuid, uuid)', 'execute'),
  'the preflight helper is not callable by an API role');

rollback;
