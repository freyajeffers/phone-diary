-- 72 — KB-W12-02E: device sync proofs and external witness anchoring
-- pgTAP: run with `npx supabase test db`
--
-- What this file proves:
--   * every accepted rpc_sync_v1 window leaves a device_sync_proofs row, chained per device
--     by sync_seq / prev_batch_sha256; a wrong predecessor is refused, and the table stays
--     append-only;
--   * the anchoring daemon's narrow role can call exactly its two job functions and cannot
--     read a table or call another RPC;
--   * the checkpoint input is zero-PII (hashes and counts only), recognises high-stakes audit
--     actions through the request queue, and resumes from the recorded chain;
--   * recording an anchor enforces sequence and predecessor continuity, requires a WORM
--     receipt, consumes the pending request, and is immutable once stored.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(45);

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).
grant usage on schema extensions to pd_witness_worker;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- --------------------------------------------------------------------------- fixtures
insert into auth.users (id) values
  ('f0000000-0000-4000-8000-000000000001'),
  ('f0000000-0000-4000-8000-000000000002');

insert into public.users (id, display_name) values
  ('f0000000-0000-4000-8000-000000000001', 'Parent W12E'),
  ('f0000000-0000-4000-8000-000000000002', 'Phone W12E');

insert into public.families (id, name, created_by, timezone) values
  ('f2000000-0000-4000-8000-00000000000a', 'House W12E',
   'f0000000-0000-4000-8000-000000000001', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('f2000000-0000-4000-8000-00000000000a', 'f0000000-0000-4000-8000-000000000001', 'owner', 'active');

insert into public.devices (
  id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('f3000000-0000-4000-8000-00000000000a', 'f2000000-0000-4000-8000-00000000000a',
        'f0000000-0000-4000-8000-000000000002', 'Private Phone Nickname',
        '-----BEGIN PUBLIC KEY-----\nplaceholder-not-used\n-----END PUBLIC KEY-----',
        'fp-w12e', 'active');

-- --------------------------------------------------------------------------- sync proof chain
set local role authenticated;
set local request.jwt.claims = '{"sub":"f0000000-0000-4000-8000-000000000002","role":"authenticated"}';

select extensions.is(
  ((public.rpc_sync_v1(jsonb_build_object(
     'cycle_id', 'cycle-1',
     'events', jsonb_build_array(
       jsonb_build_object('event_id', '10000000-0000-4000-8000-000000000001',
         'event_type', 'SCREEN_ON', 'local_seq', 1,
         'observed_at', to_char((now() - interval '1 day') at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"')),
       jsonb_build_object('event_id', '10000000-0000-4000-8000-000000000002',
         'event_type', 'SCREEN_OFF', 'local_seq', 2,
         'observed_at', to_char((now() - interval '1 day') at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"'))
     ))) -> 'events' ->> 'accepted')::int),
  2, 'a signed sync window is accepted and ingests both rows');

reset role;

select extensions.is(
  (select count(*)::int from public.device_sync_proofs
   where device_id = 'f3000000-0000-4000-8000-00000000000a'), 1,
  'an accepted sync envelope leaves exactly one proof row');

select extensions.is(
  (select sync_seq from public.device_sync_proofs
   where device_id = 'f3000000-0000-4000-8000-00000000000a'), 1::bigint,
  'the first accepted batch is sync_seq 1');

select extensions.is(
  (select prev_batch_sha256 from public.device_sync_proofs
   where device_id = 'f3000000-0000-4000-8000-00000000000a'), repeat('0', 64),
  'the first accepted batch links to sixty-four zeroes');

select extensions.is(
  (select key_fingerprint from public.device_sync_proofs
   where device_id = 'f3000000-0000-4000-8000-00000000000a'), 'fp-w12e',
  'the proof records the device''s registered key fingerprint');

select extensions.is(
  (select cycle_id from public.device_sync_proofs
   where device_id = 'f3000000-0000-4000-8000-00000000000a'), 'cycle-1',
  'the proof records the envelope cycle_id');

select extensions.is(
  (select local_seq_from || '..' || local_seq_to || ' x' || event_count
   from public.device_sync_proofs
   where device_id = 'f3000000-0000-4000-8000-00000000000a'), '1..2 x2',
  'the proof records the local_seq range and event count');

set local role authenticated;
set local request.jwt.claims = '{"sub":"f0000000-0000-4000-8000-000000000002","role":"authenticated"}';
select public.rpc_sync_v1(jsonb_build_object(
  'cycle_id', 'cycle-2',
  'events', jsonb_build_array(
    jsonb_build_object('event_id', '10000000-0000-4000-8000-000000000003',
      'event_type', 'SCREEN_ON', 'local_seq', 3,
      'observed_at', to_char((now() - interval '1 day') at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"')))));
-- The identical retry must be idempotent (no third row, no chain error).
select public.rpc_sync_v1(jsonb_build_object(
  'cycle_id', 'cycle-2',
  'events', jsonb_build_array(
    jsonb_build_object('event_id', '10000000-0000-4000-8000-000000000003',
      'event_type', 'SCREEN_ON', 'local_seq', 3,
      'observed_at', to_char((now() - interval '1 day') at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"')))));
reset role;

select extensions.is(
  (select count(*)::int from public.device_sync_proofs
   where device_id = 'f3000000-0000-4000-8000-00000000000a'), 2,
  'a retried envelope does not add a duplicate proof');

select extensions.is(
  (select p.sync_seq from public.device_sync_proofs p
   where p.device_id = 'f3000000-0000-4000-8000-00000000000a'
   order by p.sync_seq desc limit 1), 2::bigint,
  'the second accepted batch is sync_seq 2');

select extensions.ok(
  (select p.prev_batch_sha256 = (select q.batch_sha256 from public.device_sync_proofs q
                                  where q.device_id = p.device_id and q.sync_seq = 1)
   from public.device_sync_proofs p
   where p.device_id = 'f3000000-0000-4000-8000-00000000000a' and p.sync_seq = 2),
  'the second batch''s predecessor is the first batch''s digest');

-- A wrong registered fingerprint is refused by rpc_sync_v1 (PT403 DEVICE_PROOF_MISMATCH).
set local role authenticated;
set local request.jwt.claims = '{"sub":"f0000000-0000-4000-8000-000000000002","role":"authenticated"}';
select extensions.throws_ok(
  $$select public.rpc_sync_v1(jsonb_build_object(
      'cycle_id', 'cycle-bad',
      'proof', jsonb_build_object('device_key_fingerprint', 'someone-else'),
      'events', jsonb_build_array(
        jsonb_build_object('event_id', '10000000-0000-4000-8000-000000000004',
          'event_type', 'SCREEN_ON', 'local_seq', 4,
          'observed_at', to_char((now() - interval '1 day') at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"')))))$$,
  'PT403', 'DEVICE_PROOF_MISMATCH', 'a proof naming another key fingerprint is refused');
reset role;

-- A caller-supplied predecessor that does not continue the chain is refused.
select extensions.throws_ok(
  $$insert into public.device_sync_proofs (family_id, device_id, batch_sha256, prev_batch_sha256)
    values ('f2000000-0000-4000-8000-00000000000a', 'f3000000-0000-4000-8000-00000000000a',
            repeat('e', 64), repeat('c', 64))$$,
  'PT409', 'SYNC_PROOF_CHAIN_BROKEN', 'a proof with the wrong predecessor is refused');

select extensions.throws_ok(
  $$update public.device_sync_proofs set batch_sha256 = repeat('f', 64)
    where device_id = 'f3000000-0000-4000-8000-00000000000a'$$,
  'PT403', 'APPEND_ONLY', 'a recorded sync proof cannot be rewritten');

-- --------------------------------------------------------------------------- queue + zero-PII inputs
select public.append_audit(
  'f2000000-0000-4000-8000-00000000000a', 'user', 'f0000000-0000-4000-8000-000000000001',
  'PUBLISH_POLICY', 'device', 'f3000000-0000-4000-8000-00000000000a', '{}'::jsonb);

select extensions.is(
  (select count(*)::int from public.witness_anchor_requests
   where family_id = 'f2000000-0000-4000-8000-00000000000a' and action = 'PUBLISH_POLICY'),
  1, 'a high-stakes audit action queues an immediate anchor request');

select public.append_audit(
  'f2000000-0000-4000-8000-00000000000a', 'user', 'f0000000-0000-4000-8000-000000000001',
  'READ_SENSITIVE_DATA', 'device', 'f3000000-0000-4000-8000-00000000000a', '{}'::jsonb);

select extensions.is(
  (select count(*)::int from public.witness_anchor_requests
   where family_id = 'f2000000-0000-4000-8000-00000000000a'),
  1, 'an ordinary audit action does not queue one');

select extensions.ok(
  public.pd_witness_family_sha256('f2000000-0000-4000-8000-00000000000a') ~ '^[0-9a-f]{32}$'
  and public.pd_witness_family_sha256('f2000000-0000-4000-8000-00000000000a')
      <> 'f2000000-0000-4000-8000-00000000000a',
  'the family digest is salted, fixed-width hex and not the raw UUID');

select extensions.is(
  public.pd_witness_family_sha256('f2000000-0000-4000-8000-00000000000a'),
  public.pd_witness_family_sha256('f2000000-0000-4000-8000-00000000000a'),
  'the family digest is deterministic');

-- The anchoring role: permitted on its two job functions, denied everywhere else.
set local role pd_witness_worker;
select extensions.throws_ok(
  $$select count(*) from public.device_sync_proofs$$,
  '42501', null, 'the witness worker cannot read a table directly');
select extensions.throws_ok(
  $$select public.rpc_sync_v1('{}'::jsonb)$$,
  '42501', null, 'the witness worker cannot call an unrelated RPC');
select extensions.throws_ok(
  $$select public.rpc_ingest_events_v1('[]'::jsonb)$$,
  '42501', null, 'the witness worker cannot call the ingest RPC');
select extensions.ok(
  jsonb_array_length(public.job_witness_checkpoint_inputs_v1() -> 'families') = 1,
  'the witness worker can read checkpoint inputs');
reset role;

-- Snapshot the inputs and build the exact checkpoint body the daemon would send.
create temporary table w_input on commit drop as
select
  f ->> 'family_id' as family_id,
  f ->> 'family_id_sha256' as family_hash,
  (f ->> 'checkpoint_seq')::bigint as checkpoint_seq,
  f ->> 'prev_checkpoint_sha256' as prev_sha,
  (f ->> 'audit_seq')::bigint as audit_seq,
  f ->> 'audit_head_hash' as audit_head,
  f ->> 'device_chains_merkle_root' as merkle,
  f ->> 'latest_policy_sha256' as policy_hash,
  f -> 'device_batch_heads' as heads,
  f -> 'daily_counts' as daily,
  f ->> 'membership_set_sha256' as membership,
  f -> 'emergency_stop_devices' as emergency,
  f -> 'pending_actions' as pending
from (select public.job_witness_checkpoint_inputs_v1() -> 'families' -> 0 as f) x;

select extensions.is(
  (select jsonb_array_length(heads) from w_input), 1,
  'the checkpoint input names the device with a batch proof');

select extensions.ok(
  (select heads -> 0 ->> 'last_batch_sha256' = (select batch_sha256 from public.device_sync_proofs
     where device_id = 'f3000000-0000-4000-8000-00000000000a'
     order by sync_seq desc limit 1)
   from w_input),
  'the device batch head witnesses the newest accepted batch digest');

select extensions.is(
  (select pending ->> 0 from w_input), 'PUBLISH_POLICY',
  'the pending audit action reaches the daemon input');

select extensions.ok(
  not (public.job_witness_checkpoint_inputs_v1()::text like '%Private Phone Nickname%')
  and not (public.job_witness_checkpoint_inputs_v1()::text like '%House W12E%'),
  'checkpoint inputs carry no nickname or household name');

select extensions.ok(
  (select checkpoint_seq = 1 and prev_sha = repeat('0', 64) from w_input),
  'the first checkpoint input links to sixty-four zeroes');

create temporary table w_body on commit drop as
select jsonb_build_object(
  'v', 2,
  'family_id_sha256', family_hash,
  'checkpoint_seq', checkpoint_seq,
  'prev_checkpoint_sha256', prev_sha,
  'audit_seq', audit_seq,
  'audit_head_hash', audit_head,
  'device_chains_merkle_root', merkle,
  'device_batch_heads', heads,
  'latest_policy_sha256', policy_hash,
  'rekor_status', 'anchored',
  'anchored_at', '2026-12-14T12:00:00Z',
  'daily_counts', daily,
  'membership_set_sha256', membership,
  'emergency_stop_devices', emergency
) as body
from w_input;

select extensions.ok(
  (select not (body::text like '%f2000000-0000-4000-8000-00000000000a%')
     and not (body::text like '%f3000000-0000-4000-8000-00000000000a%')
     and not (body::text like '%Private Phone Nickname%')
     and not (body::text like '%House W12E%')
   from w_body),
  'the checkpoint body carries no raw family id, device id, nickname or name');

-- The worker can call the record function (reaches validation, not a permission error).
set local role pd_witness_worker;
select extensions.throws_ok(
  $$select public.job_record_witness_anchor_v1(null, 1, repeat('0',64), '{}'::jsonb, repeat('a',64), '{}'::jsonb)$$,
  'PT400', 'VALIDATION_FAILED', 'the witness worker can call the record function');
reset role;

-- --------------------------------------------------------------------------- record anchors
select extensions.is(
  (public.job_record_witness_anchor_v1(
     'f2000000-0000-4000-8000-00000000000a', 1, repeat('0', 64),
     (select body from w_body), repeat('a', 64),
     jsonb_build_object(
       'worm', jsonb_build_object('key', 'checkpoints/' || (select family_hash from w_input) || '/chk_000000000001.json'),
       'rekor', jsonb_build_object('log_index', 148291044))) ->> 'witness_kind'),
  'rekor+worm', 'recording an anchor derives the witness kind from receipts');

select extensions.is(
  (select checkpoint_seq from public.witness_checkpoints
   where family_id = 'f2000000-0000-4000-8000-00000000000a'), 1::bigint,
  'the family checkpoint row is stored with its sequence');

select extensions.is(
  (select count(*)::int from public.witness_anchor_requests
   where family_id = 'f2000000-0000-4000-8000-00000000000a' and consumed_at is not null),
  1, 'recording the anchor consumes the pending request');

select extensions.throws_ok(
  $$select public.job_record_witness_anchor_v1(
      'f2000000-0000-4000-8000-00000000000a', 1, repeat('0', 64),
      (select body from w_body), repeat('a', 64),
      jsonb_build_object('worm', jsonb_build_object('key', 'k')))$$,
  'PT409', 'CHECKPOINT_SEQUENCE_BROKEN', 'a repeated checkpoint sequence is refused');

select extensions.ok(
  (select f ->> 'checkpoint_seq' = '2' and f ->> 'prev_checkpoint_sha256' = repeat('a', 64)
   from (select public.job_witness_checkpoint_inputs_v1() -> 'families' -> 0 as f) x),
  'the next checkpoint input continues from the recorded digest');

-- seq 2 with the wrong predecessor is refused.
select extensions.throws_ok(
  $$select public.job_record_witness_anchor_v1(
      'f2000000-0000-4000-8000-00000000000a', 2, repeat('0', 64),
      (select jsonb_set(body, '{checkpoint_seq}', '2') from w_body), repeat('b', 64),
      jsonb_build_object('worm', jsonb_build_object('key', 'k')))$$,
  'PT409', 'CHECKPOINT_CHAIN_BROKEN', 'a checkpoint with the wrong predecessor is refused');

select extensions.throws_ok(
  $$select public.job_record_witness_anchor_v1(
      'f2000000-0000-4000-8000-00000000000a', 2, repeat('a', 64),
      (select jsonb_set(body, '{checkpoint_seq}', '2') from w_body), repeat('b', 64),
      jsonb_build_object('rekor', jsonb_build_object('log_index', 1)))$$,
  'PT400', 'VALIDATION_FAILED', 'a checkpoint without a WORM receipt is refused');

select extensions.throws_ok(
  $$select public.job_record_witness_anchor_v1(
      'f2000000-0000-4000-8000-00000000000a', 2, repeat('a', 64),
      (select jsonb_set(jsonb_set(body, '{checkpoint_seq}', '2'), '{family_id_sha256}', to_jsonb(repeat('9', 32))) from w_body),
      repeat('b', 64), jsonb_build_object('worm', jsonb_build_object('key', 'k')))$$,
  'PT400', 'VALIDATION_FAILED', 'a checkpoint naming another family hash is refused');

select extensions.is(
  (public.job_record_witness_anchor_v1(
     'f2000000-0000-4000-8000-00000000000a', 2, repeat('a', 64),
     (select jsonb_set(body, '{checkpoint_seq}', '2') from w_body), repeat('b', 64),
     jsonb_build_object('worm', jsonb_build_object('key', 'k'),
                        'rekor', jsonb_build_object('log_index', 148291045),
                        'tsa', jsonb_build_object('url', 'https://tsa.example'))) ->> 'witness_kind'),
  'rekor+rfc3161+worm', 'a checkpoint with Rekor and RFC 3161 receipts records both');

select extensions.throws_ok(
  $$update public.witness_checkpoints set checkpoint_sha256 = repeat('0', 64)
    where family_id = 'f2000000-0000-4000-8000-00000000000a'$$,
  'PT403', 'APPEND_ONLY', 'a recorded witness checkpoint cannot be rewritten');

select extensions.throws_ok(
  $$delete from public.witness_checkpoints
    where family_id = 'f2000000-0000-4000-8000-00000000000a'$$,
  'PT403', 'APPEND_ONLY', 'a recorded witness checkpoint cannot be deleted');

select extensions.throws_ok(
  $$update public.witness_anchor_requests set action = 'FORGED'
    where family_id = 'f2000000-0000-4000-8000-00000000000a'$$,
  'PT403', 'APPEND_ONLY', 'an anchor request cannot be rewritten');

select extensions.throws_ok(
  $$update public.witness_anchor_requests set consumed_at = now() - interval '1 hour'
    where family_id = 'f2000000-0000-4000-8000-00000000000a'$$,
  'PT403', 'APPEND_ONLY', 'a consumed anchor request cannot be consumed again');

select extensions.is(
  (select count(*)::int from public.witness_checkpoints
   where family_id = 'f2000000-0000-4000-8000-00000000000a'),
  2, 'exactly two family checkpoints were recorded');

-- An authenticated parent still cannot read the witness tables or call the job functions.
set local role authenticated;
set local request.jwt.claims = '{"sub":"f0000000-0000-4000-8000-000000000001","role":"authenticated"}';
select extensions.throws_ok(
  $$select public.job_witness_checkpoint_inputs_v1()$$,
  '42501', null, 'an authenticated parent cannot read checkpoint inputs');
select extensions.throws_ok(
  $$select count(*) from public.witness_checkpoints$$,
  '42501', null, 'an authenticated parent cannot read witness checkpoints directly');
select extensions.throws_ok(
  $$select public.pd_witness_family_sha256('f2000000-0000-4000-8000-00000000000a')$$,
  '42501', null, 'the salt helper is not callable by an API role');
reset role;

select * from extensions.finish();
rollback;
