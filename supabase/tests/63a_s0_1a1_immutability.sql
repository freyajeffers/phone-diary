-- 63a — Wave S0-1 A1: archive parity, ALWAYS-on guards, witness checkpoints, DDL audit
-- pgTAP: run with `npx supabase test db`
--
-- §1–2 of the Wave S0-1 checklist, in one file because they are one invariant: what the
-- archive holds is what the live table held, and neither can be rewritten afterwards.
--
-- The plan count is fixed below; every assertion is grouped under the finding it closes.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(68);

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- fixtures: two households, because isolation is half of what the view promises
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('e1000000-0000-0000-0000-000000000001'),
  ('e1000000-0000-0000-0000-000000000002');

insert into public.users (id, display_name) values
  ('e1000000-0000-0000-0000-000000000001', 'Owner A'),
  ('e1000000-0000-0000-0000-000000000002', 'Owner B');

insert into public.families (id, name, created_by, timezone) values
  ('e2000000-0000-0000-0000-00000000000a', 'House A', 'e1000000-0000-0000-0000-000000000001', 'UTC'),
  ('e2000000-0000-0000-0000-00000000000b', 'House B', 'e1000000-0000-0000-0000-000000000002', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('e2000000-0000-0000-0000-00000000000a', 'e1000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('e2000000-0000-0000-0000-00000000000b', 'e1000000-0000-0000-0000-000000000002', 'owner', 'active');

insert into public.devices (id, family_id, nickname, public_key_pem, key_fingerprint, enrollment_state) values
  ('e3000000-0000-0000-0000-00000000000a', 'e2000000-0000-0000-0000-00000000000a',
   'Phone A', 'key-a', 'fp-a', 'active'),
  ('e3000000-0000-0000-0000-00000000000b', 'e2000000-0000-0000-0000-00000000000b',
   'Phone B', 'key-b', 'fp-b', 'active');

-- An expired v2 event for house A: the row the offload has to carry every chain column
-- for. `sync_proof_id` names the proof below, so the reference is a real one.
insert into public.device_sync_proofs (id, family_id, device_id, batch_sha256,
                                       envelope_version, local_seq_from, local_seq_to, event_count)
values ('e4000000-0000-0000-0000-000000000001', 'e2000000-0000-0000-0000-00000000000a',
        'e3000000-0000-0000-0000-00000000000a', repeat('a', 64), 2, 6, 7, 2);

insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  retention_expires_at, payload, hash_version, sync_proof_id, local_seq)
values ('e2000000-0000-0000-0000-00000000000a', 'e3000000-0000-0000-0000-00000000000a',
        gen_random_uuid(), 'APP_FOREGROUND_STARTED', now() - interval '9 days',
        now() - interval '9 days', now() - interval '1 day', '{"app":"expired A"}'::jsonb,
        2, 'e4000000-0000-0000-0000-000000000001', 7);

-- A live event for house B: the row a leaky view would hand to house A.
insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  retention_expires_at, payload)
values ('e2000000-0000-0000-0000-00000000000b', 'e3000000-0000-0000-0000-00000000000b',
        gen_random_uuid(), 'APP_FOREGROUND_STARTED', now() - interval '1 hour',
        now() - interval '1 hour', now() + interval '6 days', '{"app":"live B"}'::jsonb);

insert into public.policies (id, family_id, device_id, created_by) values
  ('e6000000-0000-0000-0000-000000000001', 'e2000000-0000-0000-0000-00000000000a',
   'e3000000-0000-0000-0000-00000000000a', 'e1000000-0000-0000-0000-000000000001');

insert into public.policy_revisions (
  policy_id, family_id, device_id, revision, body, envelope, body_sha256, signature,
  signing_key_id, published_by)
values ('e6000000-0000-0000-0000-000000000001', 'e2000000-0000-0000-0000-00000000000a',
        'e3000000-0000-0000-0000-00000000000a', 1, '{}'::jsonb, '{}'::jsonb,
        repeat('c', 64), 'sig', 'test-key', 'e1000000-0000-0000-0000-000000000001');

insert into public.policy_acknowledgements (family_id, device_id, revision, result)
values ('e2000000-0000-0000-0000-00000000000a', 'e3000000-0000-0000-0000-00000000000a',
        1, 'applied');

insert into public.usage_buckets (
  family_id, device_id, local_date, timezone, package_name, category,
  foreground_seconds, source, completeness)
values ('e2000000-0000-0000-0000-00000000000a', 'e3000000-0000-0000-0000-00000000000a',
        current_date, 'UTC', 'com.example.one', 'other', 120, 'usage_stats', 'complete');

-- Only one key may be active at a time, so the probe holds the slot and any key a seed
-- left behind is retired for the length of this transaction. Both are rolled back.
update public.signing_keys set status = 'retired' where status = 'active';
insert into public.signing_keys (key_id, public_key_pem) values ('s01a1-probe-key', 'pem-one');

insert into public.family_parent_keys (family_id, user_id, key_fingerprint, public_key_pem)
values ('e2000000-0000-0000-0000-00000000000a', 'e1000000-0000-0000-0000-000000000001',
        'fp-parent-a', 'pem-parent-a');

-- ---------------------------------------------------------------------------
-- §1 R9-PG-01 — the view carries both security options
-- ---------------------------------------------------------------------------
-- The cross-household case below is read as `authenticated` through the view, which is
-- what the finding asks for. `security_invoker` makes that read depend on the caller's
-- grants on *both* base tables, so `archived_device_events` carries a `SELECT` grant to
-- `authenticated` (its RLS policy decides the rows). `KB-S0-1A3` revokes direct `SELECT`
-- on the Class D tables and moves every read behind an audited `SECURITY DEFINER` RPC; when
-- that lands, this file's two `all_device_events` reads become a permission error rather
-- than a row count, and the assertion that belongs here is that the refusal is total. It is
-- written as the zero-row form now because that is the true behaviour of this migration.

select extensions.ok(
  (select 'security_invoker=true' = any (c.reloptions) from pg_class c
    where c.oid = 'public.all_device_events'::regclass),
  'all_device_events is security_invoker: the caller''s RLS and grants apply to both halves');

select extensions.ok(
  (select 'security_barrier=true' = any (c.reloptions) from pg_class c
    where c.oid = 'public.all_device_events'::regclass),
  'all_device_events is security_barrier: a user predicate cannot be pushed below the policies');

select extensions.is(
  (select count(*)::int
     from information_schema.columns
    where table_schema = 'public' and table_name = 'all_device_events'
      and column_name in ('hash_version', 'sync_proof_id', 'local_seq')),
  3,
  'the view projects all three v2 chain columns');

set local role authenticated;
set local request.jwt.claims =
  '{"sub":"e1000000-0000-0000-0000-000000000001","role":"authenticated"}';

-- KB-S0-1A3 revoked the API role's SELECT on this view (and on both base tables), so the
-- cross-household read is a permission error rather than a zero-row count. That is the
-- stronger of the two: a zero would also be the answer for an empty view. The row-level
-- isolation is still exercised — by the audited readers in `63c`, which run as the owner
-- and have to apply the policy themselves.
select extensions.throws_ok(
  $$ select count(*) from public.all_device_events
      where device_id = 'e3000000-0000-0000-0000-00000000000b' $$,
  '42501', null,
  'no API role reads the view at all, so a parent cannot reach another house''s events through it');

select extensions.throws_ok(
  $$ select count(*) from public.device_events $$,
  '42501', null,
  'and the base table refuses the same caller');

reset role;

select extensions.is(
  (select count(*)::int from public.all_device_events
    where device_id = 'e3000000-0000-0000-0000-00000000000b'),
  1,
  'the same row is visible to the owner session, so the isolation above is the policy and not an empty table');

-- ---------------------------------------------------------------------------
-- §2 R10-02 — the offload carries the chain and proves the copy first
-- ---------------------------------------------------------------------------
create temporary table offload_one on commit drop as
  select public.job_offload_expired_v1(100) as r;

select extensions.is(
  (select (r ->> 'verified_deleted')::int from offload_one),
  1,
  'the expired event is deleted only after its archived copy verified');

select extensions.is(
  (select count(*)::int from public.device_events
    where device_id = 'e3000000-0000-0000-0000-00000000000a'
      and payload = '{"app":"expired A"}'::jsonb),
  0,
  'the live row is gone');

select extensions.is(
  (select a.hash_version::int from public.archived_device_events a
    where a.device_id = 'e3000000-0000-0000-0000-00000000000a'),
  2,
  'hash_version survives the move into the archive');

select extensions.is(
  (select a.local_seq from public.archived_device_events a
    where a.device_id = 'e3000000-0000-0000-0000-00000000000a'),
  7::bigint,
  'local_seq survives the move');

select extensions.is(
  (select a.sync_proof_id from public.archived_device_events a
    where a.device_id = 'e3000000-0000-0000-0000-00000000000a'),
  'e4000000-0000-0000-0000-000000000001'::uuid,
  'sync_proof_id survives the move');

select extensions.is(
  (select v.archived from public.all_device_events v
    where v.device_id = 'e3000000-0000-0000-0000-00000000000a'),
  true,
  'the view now serves the archived row');

select extensions.is(
  (select v.hash_version::int from public.all_device_events v
    where v.device_id = 'e3000000-0000-0000-0000-00000000000a'),
  2,
  'and a v2 chain reads identically on the far side of the offload');

-- A same-id archive row that does not match must stop the delete. This is the case the
-- old code got wrong: it deleted on `exists (same id)` alone.
insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  retention_expires_at, payload)
values ('e2000000-0000-0000-0000-00000000000a', 'e3000000-0000-0000-0000-00000000000a',
        gen_random_uuid(), 'APP_FOREGROUND_STARTED', now() - interval '8 days',
        now() - interval '8 days', now() - interval '1 day', '{"app":"mismatch"}'::jsonb);

insert into public.archived_device_events (
  id, family_id, device_id, event_id, event_type, observed_at, recorded_at, received_at,
  timezone, status, source, payload, prev_hash, entry_hash, retention_expires_at)
select d.id, d.family_id, d.device_id, d.event_id, d.event_type, d.observed_at, d.recorded_at,
       d.received_at, d.timezone, d.status, d.source, '{"app":"replaced"}'::jsonb,
       d.prev_hash, d.entry_hash, d.retention_expires_at
from public.device_events d
where d.payload = '{"app":"mismatch"}'::jsonb;

create temporary table offload_two on commit drop as
  select public.job_offload_expired_v1(100) as r;

select extensions.is(
  (select (r ->> 'unmatched')::int from offload_two),
  1,
  'a differing archive copy is reported as unmatched');

select extensions.is(
  (select (r ->> 'verified_deleted')::int from offload_two),
  0,
  'and nothing is deleted on the strength of it');

select extensions.is(
  (select count(*)::int from public.device_events
    where device_id = 'e3000000-0000-0000-0000-00000000000a'
      and payload = '{"app":"mismatch"}'::jsonb),
  1,
  'the live row stays live when its archive copy does not match');

-- ---------------------------------------------------------------------------
-- §3 R9-PG-03 — expired commands are archived, not destroyed
-- ---------------------------------------------------------------------------
insert into public.commands (id, family_id, device_id, kind, expires_at, state, applied_at)
values ('e7000000-0000-0000-0000-000000000001', 'e2000000-0000-0000-0000-00000000000a',
        'e3000000-0000-0000-0000-00000000000a', 'pause',
        now() - interval '30 days', 'applied', now() - interval '30 days');

select extensions.is(
  public.job_archive_commands_v1(7),
  1,
  'one terminal command past its window is archived');

select extensions.is(
  (select a.state from public.archived_commands a
    where a.id = 'e7000000-0000-0000-0000-000000000001'),
  'applied',
  'the archived command keeps its terminal state');

select extensions.is(
  (select count(*)::int from public.commands
    where id = 'e7000000-0000-0000-0000-000000000001'),
  0,
  'and it left the live table only after the copy was verified');

-- ---------------------------------------------------------------------------
-- §4 R6-02 — archived_device_events: update, delete and truncate are all refused
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$update public.archived_device_events set payload = '{}'::jsonb$$,
  'PT403', 'APPEND_ONLY',
  'an archived event cannot be rewritten');

select extensions.throws_ok(
  $$delete from public.archived_device_events$$,
  'PT403', 'APPEND_ONLY',
  'an archived event cannot be deleted outside a shed or a purge');

select extensions.throws_ok(
  $$truncate public.archived_device_events$$,
  'PT403', 'APPEND_ONLY',
  'an archived event table cannot be truncated');

-- ---------------------------------------------------------------------------
-- §5 R7-03 — what a parent published and what the phone answered
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$update public.policy_revisions set body = '{"tampered":true}'::jsonb$$,
  'PT403', 'APPEND_ONLY',
  'a published policy revision cannot be rewritten');

select extensions.throws_ok(
  $$delete from public.policy_revisions$$,
  'PT403', 'APPEND_ONLY',
  'a published policy revision cannot be deleted ad hoc');

-- Postgres refuses this one itself: `app_capture_blocks.policy_revision_id` (added in
-- 20261209204000) references `policy_revisions`, so the truncate fails on the foreign key
-- before a BEFORE TRUNCATE trigger is reached — the same shape as `device_events` above.
-- The guard is still attached, and asserted next, for the day that reference changes.
select extensions.throws_ok(
  $$truncate public.policy_revisions$$,
  '0A000', null,
  'the policy revision table cannot be truncated: a foreign key refuses it');

select extensions.ok(
  exists (
    select 1 from pg_trigger t
    where t.tgrelid = 'public.policy_revisions'::regclass
      and t.tgname = 'policy_revisions_truncate_guard'
      and t.tgenabled = 'A'),
  'and it carries its own ENABLE ALWAYS truncate guard as well');

select extensions.throws_ok(
  $$update public.policy_acknowledgements set result = 'applied'::text where result = 'applied'$$,
  'PT403', 'APPEND_ONLY',
  'a phone''s acknowledgement cannot be rewritten');

select extensions.throws_ok(
  $$delete from public.policy_acknowledgements$$,
  'PT403', 'APPEND_ONLY',
  'an acknowledgement cannot be deleted ad hoc');

select extensions.throws_ok(
  $$truncate public.policy_acknowledgements$$,
  'PT403', 'APPEND_ONLY',
  'the acknowledgement table cannot be truncated');

-- ---------------------------------------------------------------------------
-- §6 usage_buckets, device_events, audit_log
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$delete from public.usage_buckets$$,
  'PT403', 'APPEND_ONLY',
  'a usage bucket cannot be deleted ad hoc');

select extensions.throws_ok(
  $$truncate public.usage_buckets$$,
  'PT403', 'APPEND_ONLY',
  'the usage table cannot be truncated');

select extensions.throws_ok(
  $$update public.device_events set payload = '{}'::jsonb$$,
  'PT403', 'APPEND_ONLY',
  'a captured event cannot be rewritten');

-- Postgres refuses this one itself: `event_embeddings` references `device_events`, so the
-- truncate fails on the foreign key before a BEFORE TRUNCATE trigger is reached. The guard
-- is still attached (asserted next) for the day that reference changes.
select extensions.throws_ok(
  $$truncate public.device_events$$,
  '0A000', null,
  'the live event table cannot be truncated: a foreign key refuses it');

select extensions.ok(
  exists (
    select 1 from pg_trigger t
    where t.tgrelid = 'public.device_events'::regclass
      and t.tgname = 'device_events_truncate_guard'
      and t.tgenabled = 'A'),
  'and it carries its own ENABLE ALWAYS truncate guard as well');

select extensions.throws_ok(
  $$truncate public.audit_log$$,
  'PT403', 'APPEND_ONLY',
  'the audit chain cannot be truncated');

-- ---------------------------------------------------------------------------
-- §7 R10-01 — key material is immutable, rotation is one-way, nothing is removed
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$update public.signing_keys set public_key_pem = 'pem-two' where key_id = 's01a1-probe-key'$$,
  'PT403', 'IMMUTABLE_COLUMNS',
  'a signing key''s material cannot be edited');

-- Rotation is not mutation: retiring the live key is the one update the guard allows.
select extensions.lives_ok(
  $$update public.signing_keys set status = 'retired' where key_id = 's01a1-probe-key'$$,
  'the live key can still be retired, so rotation still works');

select extensions.ok(
  (select s.retired_at is not null from public.signing_keys s
    where s.key_id = 's01a1-probe-key'),
  'and the guard stamps retired_at rather than leaving a retired key undated');

select extensions.throws_ok(
  $$update public.signing_keys set status = 'revoked' where key_id = 's01a1-probe-key'$$,
  'PT409', 'CONFLICT_STATE',
  'a retired key is terminal');

select extensions.throws_ok(
  $$delete from public.signing_keys where key_id = 's01a1-probe-key'$$,
  'PT403', 'APPEND_ONLY',
  'a published signing key cannot be deleted');

select extensions.throws_ok(
  $$truncate public.signing_keys$$,
  'PT403', 'APPEND_ONLY',
  'the signing key table cannot be truncated');

select extensions.throws_ok(
  $$update public.family_parent_keys set public_key_pem = 'pem-other'$$,
  'PT403', 'IMMUTABLE_COLUMNS',
  'a parent custody key''s material cannot be edited');

select extensions.throws_ok(
  $$delete from public.family_parent_keys$$,
  'PT403', 'APPEND_ONLY',
  'a parent custody key cannot be deleted ad hoc');

-- ---------------------------------------------------------------------------
-- §8 sync proofs, witness chain and the command archive
-- ---------------------------------------------------------------------------
-- These guards are per row: `UPDATE ... WHERE` over an empty table raises nothing at all,
-- so a fresh database would report the guard as missing. The checkpoint row is created
-- here for the probe to attack (and `witness_one` below relies on a checkpoint existing
-- anyway). Nothing is asserted by this call — it is the fixture.
select public.job_witness_checkpoint_v1();

select extensions.throws_ok(
  $$update public.device_sync_proofs set batch_sha256 = repeat('f', 64)$$,
  'PT403', 'APPEND_ONLY',
  'a sync proof cannot be rewritten');

select extensions.throws_ok(
  $$delete from public.device_sync_proofs$$,
  'PT403', 'APPEND_ONLY',
  'a sync proof cannot be deleted ad hoc');

select extensions.throws_ok(
  $$update public.witness_checkpoints set catalog_digest = '{}'::jsonb$$,
  'PT403', 'APPEND_ONLY',
  'a witness checkpoint cannot be rewritten');

select extensions.throws_ok(
  $$delete from public.witness_checkpoints$$,
  'PT403', 'APPEND_ONLY',
  'a witness checkpoint cannot be deleted');

select extensions.throws_ok(
  $$truncate public.witness_checkpoints$$,
  'PT403', 'APPEND_ONLY',
  'the witness chain cannot be truncated');

select extensions.throws_ok(
  $$update public.archived_commands set state = 'expired'$$,
  'PT403', 'APPEND_ONLY',
  'an archived command cannot be rewritten');

-- ---------------------------------------------------------------------------
-- §9 R10-06 — a tenant row may only be deleted by a running deletion job
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$delete from public.families where id = 'e2000000-0000-0000-0000-00000000000a'$$,
  'PT403', 'APPEND_ONLY',
  'a family cannot be deleted ad hoc, even by the owner of the session');

select extensions.is(
  (select count(*)::int from public.families where id = 'e2000000-0000-0000-0000-00000000000a'),
  1,
  'and the refusal changed nothing');

-- A job that is running for house B must not authorise a delete of house A: the marker
-- names one family, and the guard reads the row rather than the marker alone.
insert into public.deletion_jobs (family_id, family_fingerprint, receipt_code, state)
values ('e2000000-0000-0000-0000-00000000000b', repeat('d', 64), repeat('e', 64), 'running');

select set_config('app.family_deletion', 'e2000000-0000-0000-0000-00000000000b', true);

select extensions.throws_ok(
  $$delete from public.families where id = 'e2000000-0000-0000-0000-00000000000a'$$,
  'PT403', 'APPEND_ONLY',
  'a deletion job for one household does not authorise deleting another');

select extensions.throws_ok(
  $$delete from public.usage_buckets where family_id = 'e2000000-0000-0000-0000-00000000000a'$$,
  'PT403', 'APPEND_ONLY',
  'nor does it authorise deleting that household''s evidence');

-- The same statement, with the marker naming the household the job is for, is the one
-- lawful path.
select extensions.lives_ok(
  $$delete from public.usage_buckets where family_id = 'e2000000-0000-0000-0000-00000000000b'$$,
  'a verified, running purge may delete the household it names');

select set_config('app.family_deletion', '', true);

-- The fixture marker is a separate path and needs the owner: the API roles can never be
-- the table's owner, so a leaked connection cannot use it.
select extensions.throws_ok(
  $$delete from public.policy_acknowledgements$$,
  'PT403', 'APPEND_ONLY',
  'a fixture rewind is not implied by anything else');

-- ---------------------------------------------------------------------------
-- §10 R9-PG-02 — every guard on the protected set is ENABLE ALWAYS
-- ---------------------------------------------------------------------------
select extensions.is(
  (select count(*)::int
     from pg_trigger t
     join pg_class c on c.oid = t.tgrelid
     join pg_namespace n on n.oid = c.relnamespace
     join pg_proc p on p.oid = t.tgfoid
    where n.nspname = 'public'
      and not t.tgisinternal
      and c.relname = any (array[
        'device_events', 'archived_device_events', 'audit_log', 'policy_revisions',
        'policy_acknowledgements', 'usage_buckets', 'signing_keys', 'family_parent_keys',
        'device_sync_proofs', 'witness_checkpoints', 'archived_commands'])
      and p.proname = any (array[
        'deny_update', 'deny_truncate', 'guard_signing_key_transition',
        'guard_tenant_delete', 'pd_audit_delete_guard', 'pd_guard_archive_write',
        'chain_device_events'])
      and t.tgenabled <> 'A'),
  0,
  'no guard on the eleven protected tables is left in ORIGIN or REPLICA mode');

select extensions.is(
  (select count(distinct c.relname)::int
     from pg_trigger t
     join pg_class c on c.oid = t.tgrelid
     join pg_namespace n on n.oid = c.relnamespace
    where n.nspname = 'public'
      and not t.tgisinternal
      and t.tgenabled = 'A'
      and c.relname = any (array[
        'device_events', 'archived_device_events', 'audit_log', 'policy_revisions',
        'policy_acknowledgements', 'usage_buckets', 'signing_keys', 'family_parent_keys',
        'device_sync_proofs', 'witness_checkpoints', 'archived_commands'])),
  11,
  'all eleven protected tables carry at least one ENABLE ALWAYS trigger');

-- Firing under `session_replication_role = replica` is the behaviour ALWAYS exists for,
-- and proving it needs a superuser. On a migration role that is not one, say so rather
-- than silently counting an untested claim.
select coalesce((select r.rolsuper from pg_roles r where r.rolname = current_user), false)
  as pd_is_superuser
\gset

\if :pd_is_superuser
-- Same reason as the witness probe: the guard raises per row, and an update over an empty
-- audit_log raises nothing, which would report "the ALWAYS guard is missing" on a database
-- that has simply never been written to.
select public.append_audit(
  'e2000000-0000-0000-0000-00000000000a', 'user',
  'e1000000-0000-0000-0000-000000000001', 'PROBE_FIXTURE', 'device',
  'e3000000-0000-0000-0000-00000000000a', '{}'::jsonb);

set local session_replication_role = replica;

select extensions.throws_ok(
  $$update public.audit_log set detail = '{"tampered":true}'::jsonb$$,
  'PT403', 'APPEND_ONLY',
  'an ALWAYS guard still fires when the session claims to be a replica');

reset session_replication_role;
\else
select extensions.skip('session_replication_role needs a superuser session', 1);
\endif

-- ---------------------------------------------------------------------------
-- §11 R9-PG-02 / R10-01 — the canonical checkpoint chain
-- ---------------------------------------------------------------------------
create temporary table witness_one on commit drop as
  select public.job_witness_checkpoint_v1() as r;

select extensions.ok(
  ((select (r ->> 'checkpoint_sha256') from witness_one) ~ '^[0-9a-f]{64}$'),
  'a checkpoint is a sha256 over the previous checkpoint and the catalogue digest');

select extensions.is(
  (select r ->> 'previous_sha256' from witness_one),
  coalesce((select w.checkpoint_sha256 from public.witness_checkpoints w
             where w.seq < ((select (r ->> 'seq')::bigint from witness_one))
             order by w.seq desc limit 1),
           repeat('0', 64)),
  'the checkpoint links to the one before it');

create temporary table witness_two on commit drop as
  select public.job_witness_checkpoint_v1() as r;

select extensions.is(
  (select r ->> 'previous_sha256' from witness_two),
  (select r ->> 'checkpoint_sha256' from witness_one),
  'and the next checkpoint names it as its predecessor');

select extensions.ok(
  ((select r -> 'catalog_digest' from witness_two) ?&
    array['triggers', 'functions', 'event_triggers', 'cron_jobs', 'schema_audit_log']),
  'the digest covers triggers, functions, event triggers, scheduled jobs and the DDL log');

select extensions.hasnt_table('public', 'audit_checkpoints',
  'there is no audit_checkpoints table: witness_checkpoints is the one canonical name');

select extensions.is(
  (select count(*)::int from pg_proc p join pg_namespace n on n.oid = p.pronamespace
    where n.nspname = 'public' and p.proname <> 'pd_catalog_digest'
      and coalesce(p.prosrc, '') like '%audit_checkpoints%'),
  0,
  'and no function still reaches for the old name');

-- ---------------------------------------------------------------------------
-- §12 R9-PG-02 — DDL is an audit event
-- ---------------------------------------------------------------------------
select extensions.has_table('public', 'schema_audit_log',
  'schema_audit_log records every DDL statement and dropped object');

select exists (select 1 from pg_event_trigger where evtname = 'pd_ddl_audit') as pd_has_ddl_audit
\gset

create table public._s01a1_ddl_probe (id int);

\if :pd_has_ddl_audit
select extensions.ok(
  (select count(*) > 0 from public.schema_audit_log l
    where l.event_name = 'ddl_command_end'
      and l.object_identity like '%_s01a1_ddl_probe%'),
  'creating a table is written to the DDL log');

drop table public._s01a1_ddl_probe;

select extensions.ok(
  (select count(*) > 0 from public.schema_audit_log l
    where l.event_name = 'sql_drop'
      and l.object_identity like '%_s01a1_ddl_probe%'),
  'dropping it is written as a sql_drop entry');

select extensions.is(
  (select count(*)::int from pg_event_trigger
    where evtname in ('pd_ddl_audit', 'pd_ddl_drop_audit')),
  2,
  'both DDL event triggers are installed');
\else
select extensions.skip('event triggers are not installed on this host', 2);
drop table public._s01a1_ddl_probe;
\endif

rollback;
