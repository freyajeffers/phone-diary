-- 73 — Wave W12-02G: the custody and proof closures
--
-- 1. `pd_release_gate_hashes` / `pd_pinned_apk_hashes` read the policy's release gate
--    (both shapes, latest revision only) for link 6.
-- 2. `rpc_update_device_info_v1` accepts the running APK SHA-256 as 64 hex digits and drops
--    anything else.
-- 3. `rpc_verification_bundle_v1` exports the `release` block and the device digest.
-- 4. `rpc_device_proof_summary_v1` answers the child's phone and refuses a caller that is
--    not a device.
-- 5. A deletion request writes an immediate FAMILY_DELETION_SCHEDULED witness receipt and
--    every member — the viewer included — can read the cooling-off notice; the receipt code
--    stays with the adults.
--
-- pgTAP: run with `supabase test db` or `tools/migrate/run.sh`.
begin;

create extension if not exists pgtap with schema extensions;
grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

select extensions.plan(26);

update public.signing_keys set status = 'retired', retired_at = now() where status = 'active';

-- ---------------------------------------------------------------------------
-- Fixtures
-- ---------------------------------------------------------------------------
insert into auth.users (id, email, email_confirmed_at) values
  ('f1000000-0000-4000-8000-000000000001', 'w12g-owner@example.test', now()),
  ('f1000000-0000-4000-8000-000000000002', 'w12g-parent@example.test', now()),
  ('f1000000-0000-4000-8000-000000000003', 'w12g-child@example.test', now()),
  ('f1000000-0000-4000-8000-000000000004', 'w12g-stranger@example.test', now());

insert into public.users (id, display_name)
select id, 'w12g fixture' from auth.users where id::text like 'f1000000-%';

insert into public.families (id, name, created_by, timezone) values
  ('f2000000-0000-4000-8000-0000000000f1', 'Proof House',
   'f1000000-0000-4000-8000-000000000001', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('f2000000-0000-4000-8000-0000000000f1', 'f1000000-0000-4000-8000-000000000001', 'owner', 'active'),
  ('f2000000-0000-4000-8000-0000000000f1', 'f1000000-0000-4000-8000-000000000002', 'parent', 'active'),
  ('f2000000-0000-4000-8000-0000000000f1', 'f1000000-0000-4000-8000-000000000003', 'viewer', 'active');

insert into public.devices (
  id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state, install_id)
values
  ('f3000000-0000-4000-8000-0000000000d1', 'f2000000-0000-4000-8000-0000000000f1',
   'f1000000-0000-4000-8000-000000000003', 'Proof phone', 'key-w12g-pem',
   'fp-w12g-0000000001', 'active', 'install-w12g-1'),
  ('f3000000-0000-4000-8000-0000000000d2', 'f2000000-0000-4000-8000-0000000000f1',
   null, 'Spare phone', 'key-w12g-pem-2',
   'fp-w12g-0000000002', 'active', 'install-w12g-2');

insert into public.signing_keys (key_id, public_key_pem, status)
values ('w12g-key', 'pem-w12g-server', 'active');

insert into public.host_secrets (name, secret)
values ('deletion_receipt_key', 'test-deletion-receipt-key-0123456789abcdef')
on conflict (name) do update set secret = excluded.secret;


insert into public.policies (id, family_id, device_id, status, current_revision, created_by)
values ('f5000000-0000-4000-8000-0000000000a1', 'f2000000-0000-4000-8000-0000000000f1',
        'f3000000-0000-4000-8000-0000000000d1', 'published', 2,
        'f1000000-0000-4000-8000-000000000001');

insert into public.policies (id, family_id, device_id, status, current_revision, created_by)
values ('f5000000-0000-4000-8000-0000000000a2', 'f2000000-0000-4000-8000-0000000000f1',
        'f3000000-0000-4000-8000-0000000000d2', 'published', 2,
        'f1000000-0000-4000-8000-000000000001');

insert into public.policy_revisions (
  policy_id, family_id, device_id, revision, body, envelope, body_sha256,
  signature, signing_key_id, published_by, envelope_version, signed_payload)
values
  -- d1: revision 1 names one hash (a…); revision 2 replaces it with the array shape (b…, c…).
  ('f5000000-0000-4000-8000-0000000000a1', 'f2000000-0000-4000-8000-0000000000f1',
   'f3000000-0000-4000-8000-0000000000d1', 1,
   jsonb_build_object('device_owner', jsonb_build_object('package_release_gates',
     jsonb_build_array(jsonb_build_object('package', 'com.jeffers.phonediary',
       'apk_sha256', repeat('a', 64))))),
   '{}'::jsonb, repeat('1', 64), repeat('A', 88), 'w12g-key',
   'f1000000-0000-4000-8000-000000000001', 2, 'x'),
  ('f5000000-0000-4000-8000-0000000000a1', 'f2000000-0000-4000-8000-0000000000f1',
   'f3000000-0000-4000-8000-0000000000d1', 2,
   jsonb_build_object('device_owner', jsonb_build_object('package_release_gates',
     jsonb_build_array(jsonb_build_object('package', 'com.jeffers.phonediary',
       'allowed_apk_sha256', jsonb_build_array(repeat('b', 64), repeat('c', 64)))))),
   '{}'::jsonb, repeat('2', 64), repeat('A', 88), 'w12g-key',
   'f1000000-0000-4000-8000-000000000001', 2, 'x'),
  -- d2: revision 1 (a…) is superseded by an object-shaped gate (d…).
  ('f5000000-0000-4000-8000-0000000000a2', 'f2000000-0000-4000-8000-0000000000f1',
   'f3000000-0000-4000-8000-0000000000d2', 1,
   jsonb_build_object('device_owner', jsonb_build_object('package_release_gates',
     jsonb_build_array(jsonb_build_object('package', 'com.jeffers.phonediary',
       'apk_sha256', repeat('a', 64))))),
   '{}'::jsonb, repeat('4', 64), repeat('A', 88), 'w12g-key',
   'f1000000-0000-4000-8000-000000000001', 2, 'x'),
  ('f5000000-0000-4000-8000-0000000000a2', 'f2000000-0000-4000-8000-0000000000f1',
   'f3000000-0000-4000-8000-0000000000d2', 2,
   jsonb_build_object('device_owner', jsonb_build_object('package_release_gates',
     jsonb_build_object('com.jeffers.phonediary', jsonb_build_object('apk_sha256', repeat('d', 64))))),
   '{}'::jsonb, repeat('5', 64), repeat('A', 88), 'w12g-key',
   'f1000000-0000-4000-8000-000000000001', 2, 'x');

-- A Class D read on this phone, for the card's "who opened your diary" list.
select public.append_audit(
  'f2000000-0000-4000-8000-0000000000f1', 'user', 'f1000000-0000-4000-8000-000000000002',
  'READ_SENSITIVE_DATA', 'device', 'f3000000-0000-4000-8000-0000000000d1',
  '{"category": "diary", "rows": 4}'::jsonb);

-- ---------------------------------------------------------------------------
-- Helpers: gate shapes, latest revision only
-- ---------------------------------------------------------------------------
select extensions.is(
  public.pd_release_gate_hashes(
    jsonb_build_object(
      'apk_sha256', upper(repeat('a', 64)),
      'allowed_apk_sha256', jsonb_build_array(repeat('b', 64), 'not-a-hash'))),
  array[repeat('a', 64), repeat('b', 64)],
  'the gate helper reads both hash shapes, lower-cases them and drops anything that is not 64 hex');

select extensions.is(
  cardinality(public.pd_release_gate_hashes('{"allowed_apk_sha256": ["nope"]}'::jsonb)),
  0,
  'a malformed gate approves nothing rather than becoming a wildcard');

select extensions.is(
  public.pd_pinned_apk_hashes('f3000000-0000-4000-8000-0000000000d2',
                              'f2000000-0000-4000-8000-0000000000f1', 'com.jeffers.phonediary'),
  array[repeat('d', 64)],
  'the pinned hashes come from the latest signed revision, in the object-shaped gate');

select extensions.is(
  public.pd_pinned_apk_hashes('f3000000-0000-4000-8000-0000000000d1',
                              'f2000000-0000-4000-8000-0000000000f1', 'com.jeffers.phonediary'),
  array[repeat('b', 64), repeat('c', 64)],
  'the array-shaped gate of the latest revision decides for the other phone');

select extensions.ok(
  not (repeat('a', 64) = any (public.pd_pinned_apk_hashes(
    'f3000000-0000-4000-8000-0000000000d1', 'f2000000-0000-4000-8000-0000000000f1', 'com.jeffers.phonediary'))),
  'the superseded revision 1 hash is not kept');

select extensions.is(
  cardinality(public.pd_pinned_apk_hashes(
    'f3000000-0000-4000-8000-0000000000d1', 'f2000000-0000-4000-8000-0000000000f1', 'other.package')),
  0,
  'a package the gate does not name has no pinned hashes');

-- ---------------------------------------------------------------------------
-- Device info: the running APK digest
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"f1000000-0000-4000-8000-000000000003","role":"authenticated"}';

select extensions.is(
  (public.rpc_update_device_info_v1(
     jsonb_build_object('apk_sha256', upper(repeat('b', 64)), 'model', 'Proof handset')) ->> 'fields')::int,
  2,
  'the phone may report its running APK SHA-256 beside any other recognised field');

select extensions.is(
  (public.rpc_update_device_info_v1(
     jsonb_build_object('apk_sha256', 'not-a-digest', 'release', '17')) ->> 'fields')::int,
  1,
  'a malformed digest is dropped, not stored; the other field still counts');

select extensions.is(
  (public.rpc_device_proof_summary_v1() #>> '{device,apk_sha256}'),
  repeat('b', 64),
  'the phone stored the digest lower-cased and its own proof summary reads it back');

select extensions.is(
  (public.rpc_device_proof_summary_v1() #>> '{device,key_fingerprint}'),
  'fp-w12g-0000000001',
  'the proof summary names the hardware key fingerprint');

select extensions.is(
  jsonb_array_length(public.rpc_device_proof_summary_v1() -> 'pinned_apk_sha256'),
  2,
  'the summary carries the parent-pinned hashes');

select extensions.is(
  public.rpc_device_proof_summary_v1() #>> '{sensitive_reads,0,category}',
  'diary',
  'the summary lists the last sensitive read with its category');

set local request.jwt.claims = '{"sub":"f1000000-0000-4000-8000-000000000002","role":"authenticated"}';
select extensions.throws_ok(
  $$ select public.rpc_device_proof_summary_v1() $$,
  'PT403', 'FORBIDDEN',
  'a parent''s browser session is not a device and gets no device summary');

set local request.jwt.claims = '{"sub":"f1000000-0000-4000-8000-000000000001","role":"authenticated"}';
reset role;

select extensions.is(
  (select info ->> 'apk_sha256' from public.devices where id = 'f3000000-0000-4000-8000-0000000000d1'),
  repeat('b', 64),
  'the stored digest is the valid one, lower-cased');

-- ---------------------------------------------------------------------------
-- Bundle link 6
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"f1000000-0000-4000-8000-000000000001","role":"authenticated"}';

create temporary table g_bundle (b jsonb);
grant insert, select on g_bundle to authenticated;
insert into g_bundle select public.rpc_verification_bundle_v1('f2000000-0000-4000-8000-0000000000f1');

select extensions.is(
  (select b #>> '{release,app_package}' from g_bundle),
  'com.jeffers.phonediary',
  'the bundle names the app package the release gate is about');

select extensions.is(
  (select b #>> '{release,devices,0,apk_sha256}' from g_bundle),
  repeat('b', 64),
  'the release block carries the running APK digest the phone reported');

select extensions.is(
  (select b #> '{release,devices,0,pinned_apk_sha256}' from g_bundle),
  jsonb_build_array(repeat('b', 64), repeat('c', 64)),
  'the release block carries the pinned hashes from the latest signed policy');

select extensions.is(
  (select b #>> '{release,devices,0,policy_revision}' from g_bundle),
  '2',
  'and the revision those hashes came from');

select extensions.is(
  (select b #>> '{devices,0,apk_sha256}' from g_bundle),
  repeat('b', 64),
  'the device row in the bundle also names its running digest');

-- ---------------------------------------------------------------------------
-- Deletion cooling-off: immediate witness receipt, visible to the child
-- ---------------------------------------------------------------------------
create temporary table g_delete (r jsonb);
grant insert, select on g_delete to authenticated;
reset role;
set local role authenticated;
set local request.jwt.claims = '{"sub":"f1000000-0000-4000-8000-000000000001","role":"authenticated"}';
insert into g_delete select public.rpc_request_family_deletion_v1(
  'f2000000-0000-4000-8000-0000000000f1', 'Proof House');

select extensions.matches(
  (select r ->> 'witness_digest' from g_delete), '^[0-9a-f]{64}$',
  'the request answers with a 64-hex witness receipt digest');

select extensions.ok(
  (select (r ->> 'execute_after')::timestamptz >= now() + interval '71 hours' from g_delete),
  'the purge still waits the full 72-hour cooling-off window');

select extensions.ok(
  (select exists (
     select 1 from public.audit_log a
      where a.family_id = 'f2000000-0000-4000-8000-0000000000f1'
        and a.action = 'FAMILY_DELETION_SCHEDULED'
        and a.detail ->> 'witness_digest' = (select r ->> 'witness_digest' from g_delete)
   )),
  'an immediate FAMILY_DELETION_SCHEDULED audit entry carries the same receipt digest');

-- The child reads the cooling-off notice: no receipt code, but the deadline and digest.
set local request.jwt.claims = '{"sub":"f1000000-0000-4000-8000-000000000003","role":"authenticated"}';
select extensions.is(
  public.rpc_family_deletion_status_v1('f2000000-0000-4000-8000-0000000000f1') ->> 'state',
  'pending_deletion',
  'a viewer can read the scheduled-deletion notice');

select extensions.is(
  public.rpc_family_deletion_status_v1('f2000000-0000-4000-8000-0000000000f1') ->> 'witness_digest',
  (select r ->> 'witness_digest' from g_delete),
  'the viewer sees the same witness receipt digest');

select extensions.is(
  public.rpc_family_deletion_status_v1('f2000000-0000-4000-8000-0000000000f1') ->> 'receipt_code',
  null,
  'the viewer is not given the owner''s receipt code');

set local request.jwt.claims = '{"sub":"f1000000-0000-4000-8000-000000000001","role":"authenticated"}';
select extensions.matches(
  public.rpc_family_deletion_status_v1('f2000000-0000-4000-8000-0000000000f1') ->> 'receipt_code',
  '^[0-9a-f]{64}$',
  'the owner still sees the receipt code');

reset role;
rollback;
