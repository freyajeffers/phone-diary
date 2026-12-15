-- 76 — KB-W12-02J: Rounds 7–8 state-machine and non-event table closure (R7-04, R7-05, R8-05)
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(21);

-- ---------------------------------------------------------------------------
-- Fixtures: one latched household with two parents and keys, one solo household
-- ---------------------------------------------------------------------------
insert into auth.users (id, email, email_confirmed_at) values
  ('a7600000-0000-0000-0000-000000000001', 'owner-r7@example.test', now()),
  ('a7600000-0000-0000-0000-000000000002', 'parent-r7@example.test', now()),
  ('a7600000-0000-0000-0000-000000000003', 'solo-r7@example.test', now()),
  ('a7600000-0000-0000-0000-000000000004', 'device-r7@device.test', null);

insert into public.users (id, display_name) values
  ('a7600000-0000-0000-0000-000000000001', 'Owner R7'),
  ('a7600000-0000-0000-0000-000000000002', 'Parent R7'),
  ('a7600000-0000-0000-0000-000000000003', 'Solo R7'),
  ('a7600000-0000-0000-0000-000000000004', 'Device R7');

insert into public.families (id, name, created_by, timezone) values
  ('f7a00000-0000-0000-0000-000000000001', 'Latched R7',
   'a7600000-0000-0000-0000-000000000001', 'UTC'),
  ('f7b00000-0000-0000-0000-000000000002', 'Solo R7',
   'a7600000-0000-0000-0000-000000000003', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('f7a00000-0000-0000-0000-000000000001', 'a7600000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('f7a00000-0000-0000-0000-000000000001', 'a7600000-0000-0000-0000-000000000002', 'parent', 'active'),
  ('f7b00000-0000-0000-0000-000000000002', 'a7600000-0000-0000-0000-000000000003', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint,
                            enrollment_state, timezone) values
  ('d7a00000-0000-0000-0000-000000000001', 'f7a00000-0000-0000-0000-000000000001',
   null, 'Latched Phone', 'k-r7a', 'fp-r7a', 'active', 'UTC'),
  ('d7a00000-0000-0000-0000-000000000002', 'f7a00000-0000-0000-0000-000000000001',
   null, 'Home Phone', 'k-r7h', 'fp-r7h', 'active', 'UTC'),
  ('d7b00000-0000-0000-0000-000000000003', 'f7b00000-0000-0000-0000-000000000002',
   'a7600000-0000-0000-0000-000000000004', 'Solo Phone', 'k-r7t', 'fp-r7t', 'active', 'UTC'),
  ('d7b00000-0000-0000-0000-000000000004', 'f7b00000-0000-0000-0000-000000000002',
   null, 'Solo Old Phone', 'k-r7s', 'fp-r7s', 'active', 'UTC');

insert into public.family_parent_keys (family_id, user_id, key_fingerprint, public_key_pem) values
  ('f7a00000-0000-0000-0000-000000000001', 'a7600000-0000-0000-0000-000000000001', 'kp-r7-owner-1', 'pem-1'),
  ('f7a00000-0000-0000-0000-000000000001', 'a7600000-0000-0000-0000-000000000002', 'kp-r7-parent-2', 'pem-2');

-- ---------------------------------------------------------------------------
-- 1–8. R7-04 / R8-05: revocation is 2-of-2 under split custody and raises a
--      critical DEVICE_REVOKED alert; a solo household is unchanged.
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"a7600000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_revoke_device_v1('d7a00000-0000-0000-0000-000000000001')$$,
  'PT403', 'SECOND_PARENT_REQUIRED',
  'a latched household cannot remove a phone on one parent''s session alone');

select extensions.is(
  (select enrollment_state from public.devices where id = 'd7a00000-0000-0000-0000-000000000001'),
  'active',
  'the refused revocation left the phone active');

select extensions.is(
  public.rpc_authorize_family_action_v1(
    'f7a00000-0000-0000-0000-000000000001', 'revoke_device', 'kp-r7-owner-1',
    repeat('s', 40), null, 'd7a00000-0000-0000-0000-000000000001', null) ->> 'state',
  'pending',
  'the first parent''s approval is pending, not enough');

set local request.jwt.claims = '{"sub":"a7600000-0000-0000-0000-000000000002","role":"authenticated"}';
select extensions.is(
  public.rpc_authorize_family_action_v1(
    'f7a00000-0000-0000-0000-000000000001', 'revoke_device', 'kp-r7-parent-2',
    repeat('t', 40), null, 'd7a00000-0000-0000-0000-000000000001', null) ->> 'state',
  'approved',
  'both parents'' approvals approve the revocation authorization');

set local request.jwt.claims = '{"sub":"a7600000-0000-0000-0000-000000000001","role":"authenticated"}';
select extensions.is(
  (public.rpc_revoke_device_v1('d7a00000-0000-0000-0000-000000000001') ->> 'alert_id') is not null,
  true,
  'the co-signed revocation succeeds and names the alert it raised');

reset role;
select extensions.is(
  (select enrollment_state from public.devices where id = 'd7a00000-0000-0000-0000-000000000001'),
  'revoked',
  'the co-signed revocation removes the phone');
select extensions.is(
  (select kind || ':' || severity from public.alerts
    where device_id = 'd7a00000-0000-0000-0000-000000000001' and state <> 'resolved'),
  'DEVICE_REVOKED:critical',
  'a revocation raises one critical DEVICE_REVOKED alert');

set local role authenticated;
set local request.jwt.claims = '{"sub":"a7600000-0000-0000-0000-000000000003","role":"authenticated"}';
select extensions.is(
  (public.rpc_revoke_device_v1('d7b00000-0000-0000-0000-000000000004') ->> 'cancelled_commands'),
  '0',
  'a single-parent household still removes a phone without a second key');

-- ---------------------------------------------------------------------------
-- 9–15. R7-04: home and retention are 2-of-2 decisions; the same approval
--       vocabulary carries them.
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"a7600000-0000-0000-0000-000000000001","role":"authenticated"}';
select extensions.throws_ok(
  $$select public.rpc_set_home_v1('f7a00000-0000-0000-0000-000000000001', 37.76, -122.44, 150, null)$$,
  'PT403', 'SECOND_PARENT_REQUIRED',
  'setting the family home needs both parents under split custody');

select public.rpc_authorize_family_action_v1(
  'f7a00000-0000-0000-0000-000000000001', 'set_home', 'kp-r7-owner-1',
  repeat('h', 40), null, null, null);
set local request.jwt.claims = '{"sub":"a7600000-0000-0000-0000-000000000002","role":"authenticated"}';
select public.rpc_authorize_family_action_v1(
  'f7a00000-0000-0000-0000-000000000001', 'set_home', 'kp-r7-parent-2',
  repeat('i', 40), null, null, null);
set local request.jwt.claims = '{"sub":"a7600000-0000-0000-0000-000000000001","role":"authenticated"}';
select extensions.is(
  (public.rpc_set_home_v1('f7a00000-0000-0000-0000-000000000001', 37.76, -122.44, 150, null) ->> 'radius_m')::int,
  150,
  'the approved set_home succeeds for both parents');

select extensions.throws_ok(
  $$select public.rpc_clear_home_v1('f7a00000-0000-0000-0000-000000000001')$$,
  'PT403', 'SECOND_PARENT_REQUIRED',
  'clearing the home also needs both parents');

select extensions.throws_ok(
  $$select public.rpc_set_retention_v1('d7a00000-0000-0000-0000-000000000002', 14)$$,
  'PT403', 'SECOND_PARENT_REQUIRED',
  'changing retention needs both parents under split custody');

select public.rpc_authorize_family_action_v1(
  'f7a00000-0000-0000-0000-000000000001', 'set_retention', 'kp-r7-owner-1',
  repeat('r', 40), null, 'd7a00000-0000-0000-0000-000000000002', null);
set local request.jwt.claims = '{"sub":"a7600000-0000-0000-0000-000000000002","role":"authenticated"}';
select public.rpc_authorize_family_action_v1(
  'f7a00000-0000-0000-0000-000000000001', 'set_retention', 'kp-r7-parent-2',
  repeat('q', 40), null, 'd7a00000-0000-0000-0000-000000000002', null);
set local request.jwt.claims = '{"sub":"a7600000-0000-0000-0000-000000000001","role":"authenticated"}';
select extensions.is(
  (public.rpc_set_retention_v1('d7a00000-0000-0000-0000-000000000002', 14) ->> 'days')::int,
  14,
  'the approved retention change is applied');

-- ---------------------------------------------------------------------------
-- 16–21. R7-04: timezone moves only on a signed heartbeat; a >2h jump is audited.
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"a7600000-0000-0000-0000-000000000004","role":"authenticated"}';
select extensions.is(
  (public.rpc_update_device_info_v1('{"model":"Test","timezone":"Asia/Tokyo"}'::jsonb) ->> 'fields')::int,
  1,
  'the unsigned device-info bag drops a timezone field instead of storing it');
reset role;
select extensions.is(
  (select timezone from public.devices where id = 'd7b00000-0000-0000-0000-000000000003'),
  'UTC',
  'device info cannot move devices.timezone');

set local role authenticated;
set local request.jwt.claims = '{"sub":"a7600000-0000-0000-0000-000000000004","role":"authenticated"}';
select public.rpc_heartbeat_v1('{"app_version":"1","timezone":"Asia/Tokyo"}'::jsonb);
reset role;
select extensions.is(
  (select timezone from public.devices where id = 'd7b00000-0000-0000-0000-000000000003'),
  'UTC',
  'a standalone unsigned heartbeat cannot move the timezone either');

set local role authenticated;
set local request.jwt.claims = '{"sub":"a7600000-0000-0000-0000-000000000004","role":"authenticated"}';
select public.rpc_sync_v1(
  '{"heartbeat":{"app_version":"1","timezone":"America/New_York"},
    "proof":{"device_signature":"dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd"}}'::jsonb);
reset role;
select extensions.is(
  (select timezone from public.devices where id = 'd7b00000-0000-0000-0000-000000000003'),
  'America/New_York',
  'a signed heartbeat moves devices.timezone');

select extensions.ok(
  exists (
    select 1 from public.audit_log
    where family_id = 'f7b00000-0000-0000-0000-000000000002'
      and action = 'DEVICE_TIMEZONE_CHANGED'
      and (detail ->> 'from_timezone') = 'UTC'
      and (detail ->> 'to_timezone') = 'America/New_York'
      and (detail ->> 'jump_over_2h')::boolean),
  'a timezone change larger than two hours is audited with its jump flag');

set local role authenticated;
set local request.jwt.claims = '{"sub":"a7600000-0000-0000-0000-000000000004","role":"authenticated"}';
select public.rpc_sync_v1(
  '{"heartbeat":{"app_version":"1","timezone":"Asia/Tokyo"}}'::jsonb);
reset role;
select extensions.is(
  (select timezone from public.devices where id = 'd7b00000-0000-0000-0000-000000000003'),
  'America/New_York',
  'a sync without a device proof heartbeat leaves the timezone where it was');

-- ---------------------------------------------------------------------------
-- 22–23. R7-05: checkpoints report the unembedded backlog and store the count.
-- ---------------------------------------------------------------------------
insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at, payload,
  retention_expires_at)
values (
  'f7b00000-0000-0000-0000-000000000002', 'd7b00000-0000-0000-0000-000000000003',
  '00000000-0000-0000-0000-0000000007a1', 'NOTIFICATION_POSTED', now(), now(),
  '{"package_name":"com.example.chat","title":"Mum"}'::jsonb,
  now() + interval '72 hours');

select extensions.is(
  (select (f ->> 'unembedded_event_count')::int
   from jsonb_array_elements(public.job_witness_checkpoint_inputs_v1() -> 'families') f
   where f ->> 'family_id' = 'f7b00000-0000-0000-0000-000000000002'),
  1,
  'the witness checkpoint input reports the unembedded event backlog');

create temporary table w76 on commit drop as
select f
from jsonb_array_elements(public.job_witness_checkpoint_inputs_v1() -> 'families') f
where f ->> 'family_id' = 'f7b00000-0000-0000-0000-000000000002';

select public.job_record_witness_anchor_v1(
  'f7b00000-0000-0000-0000-000000000002',
  (select (f ->> 'checkpoint_seq')::bigint from w76),
  (select f ->> 'prev_checkpoint_sha256' from w76),
  jsonb_build_object(
    'v', 2,
    'family_id_sha256', (select f ->> 'family_id_sha256' from w76),
    'checkpoint_seq', (select (f ->> 'checkpoint_seq')::bigint from w76),
    'prev_checkpoint_sha256', (select f ->> 'prev_checkpoint_sha256' from w76),
    'audit_seq', (select (f ->> 'audit_seq')::bigint from w76),
    'audit_head_hash', (select f ->> 'audit_head_hash' from w76),
    'device_chains_merkle_root', (select f ->> 'device_chains_merkle_root' from w76),
    'device_batch_heads', (select f -> 'device_batch_heads' from w76),
    'latest_policy_sha256', (select f ->> 'latest_policy_sha256' from w76),
    'unembedded_event_count', (select (f ->> 'unembedded_event_count')::int from w76),
    'rekor_status', 'anchored',
    'anchored_at', '2026-12-15T12:00:00Z',
    'daily_counts', (select f -> 'daily_counts' from w76),
    'membership_set_sha256', (select f ->> 'membership_set_sha256' from w76),
    'emergency_stop_devices', (select f -> 'emergency_stop_devices' from w76)),
  repeat('c', 64),
  jsonb_build_object('worm', jsonb_build_object('key', 'chk/000000000001.json')));

select extensions.is(
  (select unembedded_event_count from public.witness_checkpoints
   where family_id = 'f7b00000-0000-0000-0000-000000000002'
   order by checkpoint_seq desc limit 1),
  1,
  'the recorded witness checkpoint stores the unembedded count');

select * from extensions.finish();
rollback;
