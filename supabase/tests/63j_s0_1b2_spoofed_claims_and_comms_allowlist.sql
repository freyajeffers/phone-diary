-- 63j -- KB-S0-1B2 remainder: spoofed server/StrongBox claims and the comms allowlist
-- pgTAP: run with `npx supabase test db`
--
-- Four rules, each a claim a phone could make about itself that the server was taking
-- at face value:
--
--   §1 `permission_consents.source = 'server_policy'` is the server's provenance, and a
--      phone could file its own consent under it.
--   §2 `attestation_posture` is written from the recorded verdict, never from the request,
--      and the phone's own proof summary now says whether ANY verdict was recorded.
--   §3 `devices.attestation_level` is the server's verdict: a phone that reads its own
--      row cannot fill that column in.
--   §4 the comms `meta` bag is a closed allowlist: the RPC refuses an unknown key by name,
--      and the table trigger still narrows the bag for every writer that is not the RPC.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(18);

-- ---------------------------------------------------------------------------
-- fixtures: one household, a child phone with a granted capability, a parent phone
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('e1000000-0000-0000-0000-000000000001'),
  ('e1000000-0000-0000-0000-000000000003');

insert into public.users (id, display_name) values
  ('e1000000-0000-0000-0000-000000000001', 'Owner'),
  ('e1000000-0000-0000-0000-000000000003', 'Child');

insert into public.families (id, name, created_by) values
  ('e2000000-0000-0000-0000-000000000001', 'Claim House',
   'e1000000-0000-0000-0000-000000000001');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('e2000000-0000-0000-0000-000000000001', 'e1000000-0000-0000-0000-000000000001',
   'owner', 'active');

insert into public.devices (
  id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state, install_id
) values
  ('e3000000-0000-0000-0000-000000000001', 'e2000000-0000-0000-0000-000000000001',
   'e1000000-0000-0000-0000-000000000003', 'Claim phone', 'k-claim', 'fp-claim', 'active',
   'install-claim'),
  ('e3000000-0000-0000-0000-000000000002', 'e2000000-0000-0000-0000-000000000001',
   'e1000000-0000-0000-0000-000000000001', 'Parent phone', 'k-parent', 'fp-parent', 'active',
   'install-parent');

insert into public.device_capabilities (device_id, capability, state, checked_at) values
  ('e3000000-0000-0000-0000-000000000001', 'usage_access', 'granted', now());

-- ---------------------------------------------------------------------------
-- §1 a phone does not get to say the server decided
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"e1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_record_consent_v1('usage', true, 1, 'server_policy', null)$$,
  'PT400', 'VALIDATION_FAILED',
  'a phone cannot file its own consent under the server''s provenance');

select extensions.throws_ok(
  $$select public.rpc_record_consent_v1('usage', true, 1, 'invented', null)$$,
  'PT400', 'VALIDATION_FAILED',
  'and an invented provenance is not a fourth option');

select extensions.lives_ok(
  $$select public.rpc_record_consent_v1('usage', true, 1, 'settings', null)$$,
  'the provenance a phone actually has is still accepted');

reset role;

select extensions.is(
  (select count(*)::int from public.permission_consents where source = 'server_policy'),
  0,
  'so nothing in the record claims the server made a decision it did not make');

-- ---------------------------------------------------------------------------
-- §2 the posture is the server's verdict, and the summary says if there is one
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"e1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.is(
  public.rpc_device_proof_summary_v1() #>> '{device,attestation_verified}',
  'false',
  'before any verdict, the phone is told that nothing was ever submitted');

reset role;

update public.devices set attestation_level = 'strongbox'
 where id = 'e3000000-0000-0000-0000-000000000001';

insert into public.device_attestations (family_id, device_id, kind, security_level, verdict)
values ('e2000000-0000-0000-0000-000000000001', 'e3000000-0000-0000-0000-000000000001',
        'key_attestation', 'strongbox', '{"verified": true}'::jsonb);

set local role authenticated;
set local request.jwt.claims = '{"sub":"e1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.is(
  public.rpc_device_proof_summary_v1() #>> '{device,attestation_verified}',
  'true',
  'after one, the phone is told a verdict exists');

select extensions.is(
  public.rpc_device_proof_summary_v1() #>> '{device,attestation_last_verdict}',
  'strongbox',
  'and it is the verdict the server recorded');

select extensions.is(
  public.rpc_update_device_info_v1('{"model": "Claim", "attestation_posture": "software"}'::jsonb)
    ->> 'ok',
  'true',
  'a phone may still send a posture of its own');

reset role;

select extensions.is(
  (select info ->> 'attestation_posture' from public.devices
    where id = 'e3000000-0000-0000-0000-000000000001'),
  'strongbox',
  'but the stored badge is the recorded verdict, not the one it claimed');

-- ---------------------------------------------------------------------------
-- §3 the level is a verdict, so the phone's session cannot fill it in
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"e1000000-0000-0000-0000-000000000003","role":"authenticated"}';

-- The phone can read its own row (that is how it shows a level at all); what it must
-- not have is a way to write the verdict column. 42501 (no write grant) or a policy
-- with no write both refuse it; what must not happen is a changed row.
select extensions.is(
  (select count(*)::int from public.devices
    where id = 'e3000000-0000-0000-0000-000000000001'
      and attestation_level = 'strongbox'),
  1,
  'the phone can still read its own level, which the summary reports');

select extensions.throws_ok(
  $$update public.devices set attestation_level = 'software'
     where id = 'e3000000-0000-0000-0000-000000000001'$$,
  '42501', null,
  'but it has no write grant on the table that holds the verdict');

reset role;

select extensions.is(
  (select attestation_level from public.devices
    where id = 'e3000000-0000-0000-0000-000000000001'),
  'strongbox',
  'and the recorded verdict is untouched');

-- ---------------------------------------------------------------------------
-- §4 the meta bag: refused by the RPC, narrowed at the table
-- ---------------------------------------------------------------------------
select extensions.is(
  public.comms_metadata_allowed_keys(),
  array['media_type', 'call_state', 'sim', 'duration_source', 'sim_slot', 'is_duplicate'],
  'the vocabulary is one function, so the RPC and the trigger cannot disagree');

-- What each allowed key may contain: the six keys, every value valid, then every value
-- invalid. The allowlist names keys; the type check in clean_meta names values.
select extensions.is(
  public.comms_metadata_clean_meta(
    '{"media_type":"audio/ogg","call_state":"ringing","sim":"esim",
      "duration_source":"system","sim_slot":1,"is_duplicate":true}'::jsonb),
  '{"media_type":"audio/ogg","call_state":"ringing","sim":"esim",
    "duration_source":"system","sim_slot":1,"is_duplicate":true}'::jsonb,
  'every allowed key with a valid value survives');

select extensions.is(
  public.comms_metadata_clean_meta(
    '{"media_type":"text/plain; charset=utf-8","call_state":"connecting","sim":"dual",
      "duration_source":"guess","sim_slot":"1","is_duplicate":"yes"}'::jsonb),
  '{}'::jsonb,
  'and every one of them with an invalid value is dropped: the allowlist names keys, the type check names values');

insert into public.policies (id, family_id, device_id, current_revision, status, created_by)
values ('e7000000-0000-0000-0000-000000000001', 'e2000000-0000-0000-0000-000000000001',
        'e3000000-0000-0000-0000-000000000001', 1, 'published',
        'e1000000-0000-0000-0000-000000000001');

insert into public.policy_revisions (
  policy_id, family_id, device_id, revision, body, envelope, body_sha256, signature,
  signing_key_id, published_by)
values ('e7000000-0000-0000-0000-000000000001', 'e2000000-0000-0000-0000-000000000001',
        'e3000000-0000-0000-0000-000000000001', 1,
        '{"rules":{"collection":{"required":["comms"]}}}'::jsonb, '{}'::jsonb,
        repeat('7', 64), 'sig', 'test-key', 'e1000000-0000-0000-0000-000000000001');

insert into public.permission_consents (family_id, device_id, category, disclosure_version,
                                        enabled, source, granted_at)
values ('e2000000-0000-0000-0000-000000000001', 'e3000000-0000-0000-0000-000000000001',
        'comms', 1, true, 'settings', now());

set local role authenticated;
set local request.jwt.claims = '{"sub":"e1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_report_comms_metadata_v1(
      jsonb_build_array(jsonb_build_object(
        'kind', 'CALL_LIFECYCLE', 'direction', 'incoming',
        'occurred_at', now() - interval '1 hour',
        'peer_hash', repeat('a', 64), 'duration_seconds', 30,
        'meta', '{"call_state":"answered","sms_body":"meet me at the park"}'::jsonb)), 'granted')$$,
  'PT400', 'VALIDATION_FAILED',
  'a key outside the allowlist refuses the batch instead of being dropped');

select extensions.is(
  public.rpc_report_comms_metadata_v1(
    jsonb_build_array(jsonb_build_object(
      'kind', 'CALL_LIFECYCLE', 'direction', 'incoming',
      'occurred_at', now() - interval '1 hour',
      'peer_hash', repeat('b', 64), 'duration_seconds', 30,
      'meta', '{"call_state":"answered","sim_slot":1}'::jsonb)), 'granted') ->> 'accepted',
  '1',
  'an allowlisted bag still lands');

reset role;

insert into public.comms_metadata
  (family_id, device_id, kind, occurred_at, peer_hash, peer_hash_key, meta)
values ('e2000000-0000-0000-0000-000000000001', 'e3000000-0000-0000-0000-000000000001',
        'CALL_LIFECYCLE', now(), repeat('c', 64),
        (select comms_salt_label from public.devices
          where id = 'e3000000-0000-0000-0000-000000000001'),
        '{"call_state":"ended","preview":"hello"}'::jsonb);

select extensions.is(
  (select meta from public.comms_metadata
    where device_id = 'e3000000-0000-0000-0000-000000000001'
      and peer_hash = repeat('c', 64)),
  '{"call_state": "ended"}'::jsonb,
  'a writer that is not the RPC is still narrowed, not refused: there is no caller to tell');

select * from extensions.finish();
rollback;
