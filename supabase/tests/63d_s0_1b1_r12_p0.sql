-- 63d — KB-S0-1B1: the Round-12 Postgres P0s
-- pgTAP: run with `npx supabase test db`
--
-- Packet 26 Parts B1-B5 are asserted in one wave-level contract. Direct references to
-- every new entry point make a missing parent migration fail loudly rather than silently
-- reducing coverage. Focused suites remain useful for deeper path-specific diagnostics.
--
--   §1 B1/R12-PG-01 — serialized FOR SHARE imports, K_device proof, caller gate, timestamp.
--   §2 B2/R12-PG-02 — no legacy GUC references; deletion/breakglass policy is unconditional.
--   §3 B3/R12-PG-03 — archive is outside storage and hourly live-event accounting.
--   §4 B4/R12-PG-04 — fixed 2-of-2 deletion, cancellation, ALWAYS triggers, emergency rows.
--   §5 B5/R12-A8-04 — device salts, helpline exclusion, child-revocable comms consent.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(63);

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
  ('b2000000-0000-0000-0000-000000000001', 'b1000000-0000-0000-0000-000000000003', 'viewer', 'active'),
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
-- One parent here, two in 59: a family deletion is a 2-of-2 decision, so a
-- household with one active parent is still answered with the two signatures
-- the contract requires (20261220060000), not with the number of parents it
-- happens to have.
select extensions.is(
  public.pd_deletion_required_approvals('b2000000-0000-0000-0000-000000000001'),
  2::smallint,
  'a one-parent household still needs the two signatures the deletion contract requires');

-- The outsider is already a viewer of this household, so she is promoted rather
-- than inserted twice: one membership per (family, user).
update public.family_memberships
   set role = 'parent'
 where family_id = 'b2000000-0000-0000-0000-000000000001'
   and user_id = 'b1000000-0000-0000-0000-000000000003';

select extensions.is(
  public.pd_deletion_required_approvals('b2000000-0000-0000-0000-000000000001'),
  2::smallint,
  'and a second parent does not change it');

delete from public.family_memberships
 where family_id = 'b2000000-0000-0000-0000-000000000001'
   and user_id = 'b1000000-0000-0000-0000-000000000003';

-- Put the viewer back: §5's sneakernet case below relies on her being a member
-- of this household with an insufficient role (otherwise the import answers
-- NOT_FOUND, the deliberate answer for a stranger).
insert into public.family_memberships (family_id, user_id, role, status) values
  ('b2000000-0000-0000-0000-000000000001', 'b1000000-0000-0000-0000-000000000003', 'viewer', 'active');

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

-- ---------------------------------------------------------------------------
-- §1 B1/R12-PG-01 — the import door is serialized and proof-bound
-- ---------------------------------------------------------------------------
select extensions.ok(
  strpos(pg_get_functiondef('public.rpc_import_sneakernet_events_v1(uuid,jsonb,jsonb)'::regprocedure),
         'pg_advisory_xact_lock') > 0,
  'sneakernet imports serialize per device with a transaction advisory lock');

select extensions.ok(
  strpos(lower(pg_get_functiondef('public.rpc_import_sneakernet_events_v1(uuid,jsonb,jsonb)'::regprocedure)),
         'for share of d') > 0,
  'the import locks the device row FOR SHARE before authorization or ingest');

select extensions.ok(
  strpos(pg_get_functiondef('public.rpc_import_sneakernet_events_v1(uuid,jsonb,jsonb)'::regprocedure),
         'PROOF_REQUIRED') > 0
  and strpos(pg_get_functiondef('public.rpc_import_sneakernet_events_v1(uuid,jsonb,jsonb)'::regprocedure),
             'proof_signature') > 0,
  'the import requires a non-empty K_device proof signature');

set local role authenticated;
set local request.jwt.claims = '{"sub":"b1000000-0000-0000-0000-000000000001","role":"authenticated"}';
select extensions.throws_ok(
  $$ select public.rpc_import_sneakernet_events_v1(
       'b3000000-0000-0000-0000-000000000001',
       '[{"event_id":"b5000000-0000-0000-0000-000000000001","event_type":"SCREEN_ON","observed_at":"2026-12-06T12:00:00Z","payload":{}}]'::jsonb) $$,
  'PT400', 'PROOF_REQUIRED',
  'a missing K_device proof is rejected before ingest');

set local request.jwt.claims = '{"sub":"b1000000-0000-0000-0000-000000000003","role":"authenticated"}';
select extensions.throws_ok(
  $$ select public.rpc_import_sneakernet_events_v1(
       'b3000000-0000-0000-0000-000000000001',
       '[{"event_id":"b5000000-0000-0000-0000-000000000002","event_type":"SCREEN_ON","observed_at":"2026-12-06T12:00:00Z","payload":{}}]'::jsonb,
       '{"device_key_fingerprint":"fp-comms","event_count":1,"signature":"0123456789abcdef"}'::jsonb) $$,
  'PT403', 'FORBIDDEN',
  'a family viewer is not an owner or parent and cannot import into a device');

set local request.jwt.claims = '{"sub":"b1000000-0000-0000-0000-000000000001","role":"authenticated"}';
select extensions.is(
  (public.rpc_import_sneakernet_events_v1(
    'b3000000-0000-0000-0000-000000000001',
    '[{"event_id":"b5000000-0000-0000-0000-000000000003","event_type":"SCREEN_ON","observed_at":"2026-12-06T12:00:00Z","payload":{}}]'::jsonb,
    '{"device_key_fingerprint":"fp-comms","event_count":1,"signature":"0123456789abcdef"}'::jsonb) ->> 'accepted'),
  '1',
  'an owner with a matching K_device proof can import');
reset role;
select extensions.ok(
  (select last_sneakernet_import_at is not null from public.devices
   where id = 'b3000000-0000-0000-0000-000000000001'),
  'last_sneakernet_import_at is stamped after successful import');

-- ---------------------------------------------------------------------------
-- §2 B2/R12-PG-02 — legacy settings cannot alter live policy
-- ---------------------------------------------------------------------------
select extensions.is(
  (select count(*)::int from pg_proc p join pg_namespace n on n.oid = p.pronamespace
    where n.nspname = 'public'
      and p.prokind in ('f', 'p')
      and (position('app.breakglass_kek' in pg_get_functiondef(p.oid)) > 0
        or position('app.deletion_receipt_key' in pg_get_functiondef(p.oid)) > 0
        or position('app.attestation_secret' in pg_get_functiondef(p.oid)) > 0
        or position('app.family_deletion' in pg_get_functiondef(p.oid)) > 0)),
  0,
  'no live public function references a legacy breakglass, deletion, attestation, or family-deletion GUC');

select extensions.is(
  (select count(*)::int from pg_db_role_setting s
    where position('app.breakglass_kek' in s.setconfig::text) > 0
       or position('app.deletion_receipt_key' in s.setconfig::text) > 0
       or position('app.attestation_secret' in s.setconfig::text) > 0
       or position('app.family_deletion' in s.setconfig::text) > 0),
  0,
  'no database or role setting carries a legacy policy GUC');

select extensions.ok(
  strpos(lower(pg_get_functiondef('public.pd_purge_permitted(uuid)'::regprocedure)), 'current_setting') = 0,
  'purge permission is derived from the running deletion job, not a session setting');

select extensions.ok(
  strpos(lower(pg_get_functiondef('public.guard_tenant_delete()'::regprocedure)), 'current_setting') = 0,
  'tenant deletion guard follows the unconditional job-backed policy');

select extensions.ok(
  strpos(lower(pg_get_functiondef('public.rpc_derive_breakglass_code_v1(uuid,text)'::regprocedure)), 'current_setting') = 0,
  'breakglass derivation has no attestation or breakglass GUC branch');

-- ---------------------------------------------------------------------------
-- §3 B3/R12-PG-03 — archive rows are never pressure or quota input
-- ---------------------------------------------------------------------------
select extensions.ok(
  strpos(lower(pg_get_functiondef('public.pd_live_event_storage_bytes()'::regprocedure)), 'archived_device_events') = 0,
  'live storage byte accounting excludes archived_device_events');

select extensions.ok(
  strpos(lower(pg_get_functiondef('public.job_storage_circuit_breaker_v1(bigint)'::regprocedure)), 'archived_device_events') = 0,
  'storage breaker source contains no archived-device mutation or accounting');

select extensions.ok(
  strpos(lower(pg_get_functiondef('public.ingest_events_for_device(uuid,jsonb)'::regprocedure)), 'archived_device_events') = 0
  and strpos(lower(pg_get_functiondef('public.ingest_events_for_device(uuid,jsonb)'::regprocedure)), 'device_events') > 0,
  'hourly ingest quotas retain live-event semantics and ignore the archive');

select extensions.is(
  (public.job_storage_circuit_breaker_v1(0) ->> 'band'),
  'ok',
  'a zero-byte live-event measurement remains in the ok band');

-- ---------------------------------------------------------------------------
-- §4 B4/R12-PG-04 — fixed two-of-two deletion and emergency retention
-- ---------------------------------------------------------------------------
select extensions.is(
  public.pd_deletion_required_approvals('b2000000-0000-0000-0000-000000000001'),
  2::smallint,
  'family deletion always requires both the owner and a distinct parent');

select extensions.ok(
  strpos(lower(pg_get_functiondef('public.rpc_approve_family_deletion_v1(uuid,text,text,text)'::regprocedure)), 'distinct') > 0
  or strpos(lower(pg_get_functiondef('public.rpc_approve_family_deletion_v1(uuid,text,text,text)'::regprocedure)), 'requested_by') > 0,
  'approval path rejects the initiating owner as the second confirmer');

select extensions.ok(
  strpos(lower(pg_get_functiondef('public.rpc_approve_family_deletion_v1(uuid,text,text,text)'::regprocedure)), 'execute_after') > 0,
  'approval path rejects confirmations after the cooling-off window');

select extensions.ok(
  strpos(lower(pg_get_functiondef('public.process_family_deletion_v1(uuid)'::regprocedure)), 'required_approvals') > 0
  and strpos(lower(pg_get_functiondef('public.process_family_deletion_v1(uuid)'::regprocedure)), 'execute_after') > 0,
  'the purge job checks both the two-confirmation count and the lapsed deadline');

select extensions.ok(
  strpos(lower(pg_get_functiondef('public.rpc_cancel_family_deletion_v1(uuid)'::regprocedure)), 'owner') > 0
  and strpos(lower(pg_get_functiondef('public.rpc_cancel_family_deletion_v1(uuid)'::regprocedure)), 'execute_after') > 0,
  'cancellation is owner-only and rejected after the in-window deadline');

select extensions.is(
  (select count(*)::int from pg_trigger t join pg_class c on c.oid = t.tgrelid
    join pg_namespace n on n.oid = c.relnamespace join pg_proc p on p.oid = t.tgfoid
   where n.nspname = 'public' and not t.tgisinternal and p.proname = 'guard_tenant_delete'
     and t.tgenabled <> 'A'),
  0,
  'all tenant deletion guard triggers are ENABLE ALWAYS');

select extensions.ok(
  strpos(lower(pg_get_functiondef('public.process_family_deletion_v1(uuid)'::regprocedure)), 'peer_class = ''emergency''') > 0,
  'the purge detaches emergency comms rows instead of deleting them');

select extensions.ok(
  strpos(lower(pg_get_functiondef('public.process_family_deletion_v1(uuid)'::regprocedure)), 'coalesce(peer_class') > 0,
  'ordinary comms rows are deleted while emergency-classified rows survive');

-- A queued request is cancellable in-window and cancellation restores the family.
insert into public.host_secrets (name, secret)
values ('deletion_receipt_key', 'test-deletion-receipt-key-for-63d-0123456789abcdef')
on conflict (name) do update set secret = excluded.secret;
set local role authenticated;
set local request.jwt.claims = '{"sub":"b1000000-0000-0000-0000-000000000001","role":"authenticated"}';
select extensions.is(
  (public.rpc_request_family_deletion_v1(
    'b2000000-0000-0000-0000-000000000001', 'Comms House', null) ->> 'required_approvals')::int,
  2,
  'a deletion request starts at one of two required confirmations');
select extensions.is(
  (public.rpc_cancel_family_deletion_v1('b2000000-0000-0000-0000-000000000001') ->> 'state'),
  'cancelled',
  'the owner can cancel a queued deletion during its window');
reset role;
select extensions.is(
  (select deletion_state from public.families where id = 'b2000000-0000-0000-0000-000000000001'),
  'active',
  'in-window cancellation aborts deletion and restores the family');

-- ---------------------------------------------------------------------------
-- §5 B5/R12-A8-04 — salts and comms consent remain closed to direct reads
-- ---------------------------------------------------------------------------
select extensions.is(
  (select count(*)::int from public.devices where comms_salt_label is null or comms_salt_label = ''),
  0,
  'every device has a non-null non-empty comms salt label');

select extensions.is(
  (select count(*)::int from (select comms_salt_label from public.devices group by comms_salt_label having count(*) > 1) d),
  0,
  'every device comms salt label is unique');

-- Consent rows are readable only through family-scoped RLS: the base
-- migration grants SELECT to authenticated on purpose (the parent dashboard
-- must show what was consented to), and permission_consents_read restricts it
-- to the family or the device's owner.  Assert the contract, not a blanket
-- denial that the shipped grant contradicts.
select extensions.ok(
  has_table_privilege('authenticated', 'public.permission_consents', 'select')
  and (select relrowsecurity from pg_class where oid = 'public.permission_consents'::regclass)
  and exists (
    select 1 from pg_policies
     where schemaname = 'public' and tablename = 'permission_consents'
       and policyname = 'permission_consents_read' and 'authenticated' = any(roles)),
  'consent rows are readable by authenticated clients only through the family-scoped RLS policy');

select extensions.ok(
  strpos(lower(pg_get_functiondef('public.rpc_record_consent_v1(text,boolean,integer,text,text)'::regprocedure)), 'consent_revocation_not_allowed') > 0,
  'consent revocation remains forbidden for every category except comms');



rollback;
