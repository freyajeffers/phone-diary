-- 63d — KB-S0-1B1: the Round-12 Postgres P0s
-- pgTAP: run with `npx supabase test db`
--
-- Four of the five findings live here; the sneakernet door is asserted where it is used
-- (32_sneakernet_import.sql) and the deletion is asserted in full by its own suite
-- (59_family_deletion.sql), because a change to either is a change to that contract rather
-- than to this one. What is left is where a secret comes from, what a phone may spend, and
-- what a comms row may contain:
--
--   §2 `R12-PG-02` — the host secrets are out of `pg_db_role_setting` and out of reach of a
--      session setting.
--   §3 `R12-PG-03` — the storage breaker never mutates the archive, and the two bulk tables
--      a phone can write have a per-device hourly budget.
--   §5 `R12-A8-04` — a crisis helpline is never stored, the peer salt is per device, and
--      `comms` is the one consent a child can withdraw.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(32);

-- ---------------------------------------------------------------------------
-- fixtures: one household, one phone with a policy that collects comms
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('b1000000-0000-0000-0000-000000000001'),
  ('b1000000-0000-0000-0000-000000000002'),
  ('b1000000-0000-0000-0000-000000000003');

insert into public.users (id, display_name) values
  ('b1000000-0000-0000-0000-000000000001', 'Parent'),
  ('b1000000-0000-0000-0000-000000000002', 'Child'),
  ('b1000000-0000-0000-0000-000000000003', 'Outsider');

insert into public.families (id, name, created_by) values
  ('b2000000-0000-0000-0000-000000000001', 'Comms House',
   'b1000000-0000-0000-0000-000000000001');

-- A second household, so the "another device's label" case has somewhere to point.
insert into public.families (id, name, created_by) values
  ('b2000000-0000-0000-0000-000000000002', 'Other House',
   'b1000000-0000-0000-0000-000000000003');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('b2000000-0000-0000-0000-000000000001', 'b1000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('b2000000-0000-0000-0000-000000000002', 'b1000000-0000-0000-0000-000000000003', 'owner', 'active');

insert into public.devices (
  id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state
) values
  ('b3000000-0000-0000-0000-000000000001', 'b2000000-0000-0000-0000-000000000001',
   'b1000000-0000-0000-0000-000000000002', 'Comms phone', 'k1', 'fp-comms', 'active'),
  ('b3000000-0000-0000-0000-000000000002', 'b2000000-0000-0000-0000-000000000002',
   'b1000000-0000-0000-0000-000000000003', 'Other phone', 'k2', 'fp-other', 'active');

insert into public.signing_keys (key_id, public_key_pem, status)
select 's0b1-test-key', '-----BEGIN PUBLIC KEY-----
AAAA
-----END PUBLIC KEY-----
', 'active'
where not exists (select 1 from public.signing_keys where status = 'active');

insert into public.policies (id, family_id, device_id, created_by)
values ('b4000000-0000-0000-0000-000000000001', 'b2000000-0000-0000-0000-000000000001',
        'b3000000-0000-0000-0000-000000000001', 'b1000000-0000-0000-0000-000000000001');

insert into public.policy_revisions (
  policy_id, family_id, device_id, revision, body, envelope, body_sha256, signature,
  signing_key_id, published_by)
values (
  'b4000000-0000-0000-0000-000000000001', 'b2000000-0000-0000-0000-000000000001',
  'b3000000-0000-0000-0000-000000000001', 1,
  '{"rules":{"collection":{"required":["usage","comms"]}}}'::jsonb, '{}'::jsonb,
  repeat('1', 64), 'sig',
  (select key_id from public.signing_keys where status = 'active' limit 1),
  'b1000000-0000-0000-0000-000000000001');

insert into public.permission_consents (
  family_id, device_id, category, disclosure_version, enabled, source, granted_at
) values (
  'b2000000-0000-0000-0000-000000000001', 'b3000000-0000-0000-0000-000000000001',
  'comms', 1, true, 'onboarding', now()
);

-- ---------------------------------------------------------------------------
-- §2 R12-PG-02 — the host secrets are not settings any more
-- ---------------------------------------------------------------------------
select extensions.is(
  (select count(*)::int
     from pg_db_role_setting s
    where s.setconfig::text ~ 'app\.(breakglass_kek|deletion_receipt_key|attestation_secret)'),
  0,
  'no pg_db_role_setting row carries one of the three host secrets');

select extensions.is(
  to_regclass('public.deletion_receipt_keys'),
  null,
  'the old receipt-key table is gone, carried into host_secrets before the drop');

select extensions.is(
  (select relrowsecurity from pg_class where oid = 'public.host_secrets'::regclass),
  true,
  'the secret table has row level security on');

select extensions.is(
  (select count(*)::int from pg_policies
    where schemaname = 'public' and tablename = 'host_secrets'),
  0,
  'and no policy: it is reachable only through its definer helpers');

select extensions.is(
  has_table_privilege('authenticated', 'public.host_secrets', 'select')
    or has_table_privilege('anon', 'public.host_secrets', 'select'),
  false,
  'no API role may read the secret table');

select extensions.is(
  has_function_privilege('authenticated', 'public.pd_host_secret(text)', 'execute'),
  false,
  'and the reader itself is not executable by an API role');

-- A session that sets the setting anyway changes nothing: the key comes from the table.
select set_config('app.deletion_receipt_key', 'a-session-substitute-0123456789abcdef', true);

select extensions.is(
  (select length(public.pd_deletion_receipt_key()) >= 32),
  true,
  'a session-level app.deletion_receipt_key cannot replace the stored key');

select extensions.ok(
  public.pd_deletion_receipt_key() <> 'a-session-substitute-0123456789abcdef',
  'and the value it returns is not the one the session set');

-- Missing is missing: the failure is named, and it is the only way to get a key.
delete from public.host_secrets where name = 'breakglass_kek';

select extensions.throws_ok(
  $$ select public.pd_breakglass_kek() $$,
  'PT500', 'BREAKGLASS_KEK_MISSING',
  'with no row in host_secrets the break-glass KEK is refused by name');

insert into public.host_secrets (name, secret)
values ('breakglass_kek', 'test-breakglass-kek-for-63d-0123456789')
on conflict (name) do update set secret = excluded.secret;

-- ---------------------------------------------------------------------------
-- §3 R12-PG-03 — the archive is not a shedding candidate, and bulk writes are budgeted
-- ---------------------------------------------------------------------------
select extensions.ok(
  (select prosrc !~* '(delete[[:space:]]+from|update)[[:space:]]+public\.archived_device_events'
     from pg_proc where proname = 'job_storage_circuit_breaker_v1'),
  'the storage breaker never writes to the archive table: no delete or update names it');

select extensions.is(
  (select (public.job_storage_circuit_breaker_v1(500 * 1024 * 1024) ->> 'archive_mutated')::boolean),
  false,
  'a critical-band run reports that it mutated no archive row');

-- The per-device hourly budget, configured to one so the refusal is two rows rather than
-- two thousand. Same shape as the event budget in §19.4.
set local app.hourly_comms_budget = '1';

set local role authenticated;
set local request.jwt.claims = '{"sub":"b1000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.is(
  (public.rpc_register_comms_salt_v1('commsphone-63d') ->> 'label'),
  'commsphone-63d',
  'the phone registers a per-device salt label');

select extensions.is(
  (public.rpc_report_comms_metadata_v1(
     jsonb_build_array(
       jsonb_build_object('kind', 'CALL_LIFECYCLE', 'direction', 'incoming',
                          'occurred_at', now() - interval '2 hours',
                          'peer_hash', repeat('a', 64), 'peer_class', 'person')),
     'granted') ->> 'accepted'),
  '1',
  'the first comms row inside the budget is stored');

select extensions.throws_ok(
  $$ select public.rpc_report_comms_metadata_v1(
       jsonb_build_array(
         jsonb_build_object('kind', 'CALL_LIFECYCLE', 'direction', 'incoming',
                            'occurred_at', now() - interval '1 hour',
                            'peer_hash', repeat('b', 64), 'peer_class', 'person')),
       'granted') $$,
  'PT429', 'RATE_LIMITED',
  'a second row inside the same hour exceeds the per-device comms budget');

reset role;
set local app.hourly_enforcement_budget = '1';

set local role authenticated;

select extensions.is(
  (public.rpc_report_enforcement_decisions_v1(
     jsonb_build_array(jsonb_build_object(
       'outcome', 'blocked', 'reason_code', 'DAILY_LIMIT', 'rule_id', 'limit-1'))) ->> 'accepted'),
  '1',
  'the first enforcement decision inside the budget is stored');

select extensions.throws_ok(
  $$ select public.rpc_report_enforcement_decisions_v1(
       jsonb_build_array(jsonb_build_object(
         'outcome', 'blocked', 'reason_code', 'DAILY_LIMIT', 'rule_id', 'limit-1'))) $$,
  'PT429', 'RATE_LIMITED',
  'a second decision inside the same hour exceeds the per-device enforcement budget');

reset role;
reset app.hourly_comms_budget;
reset app.hourly_enforcement_budget;

-- ---------------------------------------------------------------------------
-- §4 R12-PG-04 — how many parents a deletion needs is the household's answer
-- ---------------------------------------------------------------------------
-- One parent here, two in 59: the fallback (no custody keys registered) is the number of
-- active parents, and the latch rule takes over when the stage-2 keys exist.
select extensions.is(
  public.pd_deletion_required_approvals('b2000000-0000-0000-0000-000000000001'),
  1::smallint,
  'a one-parent household needs the one signature it has');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('b2000000-0000-0000-0000-000000000001', 'b1000000-0000-0000-0000-000000000003', 'parent', 'active');

select extensions.is(
  public.pd_deletion_required_approvals('b2000000-0000-0000-0000-000000000001'),
  2::smallint,
  'and a second parent makes it a two-signature household');

delete from public.family_memberships
 where family_id = 'b2000000-0000-0000-0000-000000000001'
   and user_id = 'b1000000-0000-0000-0000-000000000003';

-- ---------------------------------------------------------------------------
-- §5 R12-A8-04 — helplines, the per-device salt, and a consent a child can withdraw
-- ---------------------------------------------------------------------------
set local role authenticated;

-- The phone recognises a crisis helpline before it hashes anything; the server acts on that
-- classification, counts it, and stores nothing.
select extensions.is(
  (public.rpc_report_comms_metadata_v1(
     jsonb_build_array(
       jsonb_build_object('kind', 'CALL_LIFECYCLE', 'direction', 'outgoing',
                          'occurred_at', now() - interval '3 hours',
                          'peer_hash', repeat('c', 64), 'peer_class', 'crisis_helpline')),
     'granted') ->> 'helpline_excluded'),
  '1',
  'a crisis helpline row is counted and excluded, not stored');

reset role;

select extensions.is(
  (select count(*)::int from public.comms_metadata
    where device_id = 'b3000000-0000-0000-0000-000000000001'
      and peer_hash = repeat('c', 64)),
  0,
  'nothing is stored for it');

-- The trigger is the backstop for any writer that is not this RPC.
select extensions.throws_ok(
  $$ insert into public.comms_metadata
       (family_id, device_id, kind, occurred_at, peer_hash, peer_hash_key, peer_class)
     values ('b2000000-0000-0000-0000-000000000001',
             'b3000000-0000-0000-0000-000000000001', 'CALL_LIFECYCLE', now(),
             repeat('d', 64), 'commsphone-63d', 'crisis_helpline') $$,
  'PT400', 'HELPLINE_EXCLUDED',
  'the table itself refuses a row classified as a crisis helpline');

select extensions.throws_ok(
  $$ insert into public.comms_metadata
       (family_id, device_id, kind, occurred_at, peer_hash, peer_hash_key, meta)
     values ('b2000000-0000-0000-0000-000000000001',
             'b3000000-0000-0000-0000-000000000001', 'CALL_LIFECYCLE', now(),
             repeat('e', 64), 'commsphone-63d', '{"shortcode":"988"}'::jsonb) $$,
  'PT400', 'HELPLINE_EXCLUDED',
  'a helpline number cannot hide in the metadata either');

select extensions.throws_ok(
  $$ insert into public.comms_metadata
       (family_id, device_id, kind, occurred_at, peer_hash, peer_hash_key)
     values ('b2000000-0000-0000-0000-000000000001',
             'b3000000-0000-0000-0000-000000000001', 'CALL_LIFECYCLE', now(),
             repeat('f', 64), 'family-v1') $$,
  'PT400', null,
  'the family-wide salt label is refused: the same number would hash the same everywhere');

-- The salt has to be this device's own, and 'family-v1' is not a label anyone may register.
set local role authenticated;

select extensions.throws_ok(
  $$ select public.rpc_register_comms_salt_v1('family-v1') $$,
  'PT400', null,
  'the family-wide default cannot be registered as a device label');

reset role;
update public.devices set comms_salt_label = 'anotherphone-63d'
 where id = 'b3000000-0000-0000-0000-000000000002';
set local role authenticated;

select extensions.throws_ok(
  $$ select public.rpc_report_comms_metadata_v1(
       jsonb_build_array(
         jsonb_build_object('kind', 'CALL_LIFECYCLE', 'direction', 'incoming',
                            'occurred_at', now() - interval '4 hours',
                            'peer_hash', repeat('9', 64), 'peer_class', 'person',
                            'peer_hash_key', 'anotherphone-63d')),
       'granted') $$,
  'PT409', 'SALT_NOT_REGISTERED',
  'a row hashed under another device''s label is refused');

select extensions.throws_ok(
  $$ select count(*) from public.comms_metadata $$,
  '42501', null,
  'no API role reads comms metadata through the table');

-- Consent: withdrawing `comms` is a decision the child can make, and it takes effect at the
-- gate that reads the newest row.
select extensions.is(
  (public.rpc_record_consent_v1('comms', false) ->> 'revoked')::boolean,
  true,
  'the child withdraws consent for comms metadata');

select extensions.throws_ok(
  $$ select public.rpc_report_comms_metadata_v1(
       jsonb_build_array(
         jsonb_build_object('kind', 'CALL_LIFECYCLE', 'direction', 'incoming',
                            'occurred_at', now() - interval '5 hours',
                            'peer_hash', repeat('8', 64), 'peer_class', 'person')),
       'granted') $$,
  'PT409', 'CONSENT_REQUIRED',
  'after the withdrawal the same phone is refused');

select extensions.throws_ok(
  $$ select public.rpc_record_consent_v1('location', false) $$,
  'PT409', 'CONSENT_REVOCATION_NOT_ALLOWED',
  'every other category stays enable-only: a lost permission is not a withdrawal');

reset role;

select extensions.is(
  (select enabled from public.permission_consents
    where device_id = 'b3000000-0000-0000-0000-000000000001' and category = 'comms'
    order by created_at desc limit 1),
  false,
  'the withdrawal is an append-only row, and it is the newest one');

select extensions.ok(
  (select revoked_at is not null from public.permission_consents
    where device_id = 'b3000000-0000-0000-0000-000000000001' and category = 'comms'
    order by created_at desc limit 1),
  'and it records when the child made it');

select extensions.ok(
  exists (
    select 1 from public.audit_log
    where family_id = 'b2000000-0000-0000-0000-000000000001'
      and action = 'CONSENT_REVOKED'
      and actor_type = 'device'
      and actor_id = 'b3000000-0000-0000-0000-000000000001'
  ),
  'the withdrawal is in the audit chain, recorded against the phone that made it');

select * from extensions.finish();

rollback;
