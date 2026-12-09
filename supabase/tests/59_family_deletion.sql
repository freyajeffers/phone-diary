-- 59 — COPPA/CCPA family deletion: who may ask, what the receipt says, and what is left
-- pgTAP: run with `npx supabase test db`
--
-- Two halves of a deletion are asserted: the refusals (a wrong role or a wrong name
-- changes nothing) and the completion (the family's rows are gone, the receipt still
-- verifies, and a neighbouring family is untouched).
--
-- The RPC calls run as `authenticated` because that is the role whose rules are being
-- tested; every read of `deletion_jobs` or `deletion_receipts` runs as the owner, because
-- those tables have no grants at all — the absence of a grant is itself one of the facts
-- this file relies on.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(42);

-- ---------------------------------------------------------------------------
-- Two households: one to delete, one to prove isolation
-- ---------------------------------------------------------------------------
insert into auth.users (id, email) values
  ('c1000000-0000-0000-0000-000000000001', 'owner@example.test'),
  ('c1000000-0000-0000-0000-000000000002', 'parent@example.test'),
  ('c1000000-0000-0000-0000-000000000003', 'outsider@example.test'),
  ('c1000000-0000-0000-0000-000000000004', null),
  ('c1000000-0000-0000-0000-000000000005', 'neighbour@example.test');

insert into public.users (id, display_name) values
  ('c1000000-0000-0000-0000-000000000001', 'Owner'),
  ('c1000000-0000-0000-0000-000000000002', 'Parent'),
  ('c1000000-0000-0000-0000-000000000003', 'Outsider'),
  ('c1000000-0000-0000-0000-000000000004', 'The child'),
  ('c1000000-0000-0000-0000-000000000005', 'Neighbour');

insert into public.families (id, name, created_by) values
  ('c2000000-0000-0000-0000-000000000001', 'Winslow household',
   'c1000000-0000-0000-0000-000000000001'),
  ('c2000000-0000-0000-0000-000000000002', 'Neighbour household',
   'c1000000-0000-0000-0000-000000000005');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('c2000000-0000-0000-0000-000000000001', 'c1000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('c2000000-0000-0000-0000-000000000001', 'c1000000-0000-0000-0000-000000000002', 'parent', 'active'),
  ('c2000000-0000-0000-0000-000000000002', 'c1000000-0000-0000-0000-000000000005', 'owner', 'active');

insert into public.devices (
  id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state
) values
  ('c3000000-0000-0000-0000-000000000001', 'c2000000-0000-0000-0000-000000000001',
   'c1000000-0000-0000-0000-000000000004', 'Freya''s phone', 'key-a', 'fp-a', 'active'),
  ('c3000000-0000-0000-0000-000000000002', 'c2000000-0000-0000-0000-000000000002',
   null, 'Neighbour phone', 'key-b', 'fp-b', 'active');

insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  payload, prev_hash, entry_hash, retention_expires_at
) values
  ('c2000000-0000-0000-0000-000000000001', 'c3000000-0000-0000-0000-000000000001',
   'c4000000-0000-0000-0000-000000000001', 'APP_FOREGROUND_STARTED',
   now() - interval '1 hour', now() - interval '1 hour',
   '{"package":"com.example.chat"}'::jsonb, repeat('0', 64), repeat('a', 64), now() + interval '7 days'),
  ('c2000000-0000-0000-0000-000000000001', 'c3000000-0000-0000-0000-000000000001',
   'c4000000-0000-0000-0000-000000000002', 'APP_FOREGROUND_STARTED',
   now() - interval '2 hours', now() - interval '2 hours',
   '{"package":"com.example.game"}'::jsonb, repeat('a', 64), repeat('b', 64), now() + interval '7 days'),
  ('c2000000-0000-0000-0000-000000000002', 'c3000000-0000-0000-0000-000000000002',
   'c4000000-0000-0000-0000-000000000003', 'APP_FOREGROUND_STARTED',
   now() - interval '1 hour', now() - interval '1 hour',
   '{"package":"com.example.chat"}'::jsonb, repeat('0', 64), repeat('c', 64), now() + interval '7 days');

insert into public.archived_device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at,
  payload, prev_hash, entry_hash, retention_expires_at
) values
  ('c2000000-0000-0000-0000-000000000001', 'c3000000-0000-0000-0000-000000000001',
   'c4000000-0000-0000-0000-000000000009', 'APP_FOREGROUND_STARTED',
   now() - interval '30 days', now() - interval '30 days',
   '{"package":"com.example.chat"}'::jsonb, repeat('b', 64), repeat('d', 64), now() + interval '7 days');

insert into public.permission_consents (
  family_id, device_id, category, disclosure_version, enabled, source, granted_at
) values (
  'c2000000-0000-0000-0000-000000000001', 'c3000000-0000-0000-0000-000000000001',
  'notification_text', 1, true, 'settings', now()
);

-- Three audit entries so the receipt's head and count mean something.
select public.append_audit(
  'c2000000-0000-0000-0000-000000000001', 'user',
  'c1000000-0000-0000-0000-000000000001', 'TEST_ONE', 'family',
  'c2000000-0000-0000-0000-000000000001', '{"n":1}'::jsonb);
select public.append_audit(
  'c2000000-0000-0000-0000-000000000001', 'user',
  'c1000000-0000-0000-0000-000000000001', 'TEST_TWO', 'family',
  'c2000000-0000-0000-0000-000000000001', '{"n":2}'::jsonb);
select public.append_audit(
  'c2000000-0000-0000-0000-000000000002', 'user',
  'c1000000-0000-0000-0000-000000000005', 'NEIGHBOUR_ONE', 'family',
  'c2000000-0000-0000-0000-000000000002', '{}'::jsonb);

-- ---------------------------------------------------------------------------
-- Refusals change nothing
-- ---------------------------------------------------------------------------
-- Sign with a known key. The table is authoritative, so the test replaces its row rather
-- than relying on the GUC fallback; the transaction rolls back either way.
insert into public.deletion_receipt_keys (key_id, secret)
values ('host-hmac-sha256-v1', 'test-deletion-receipt-key-0123456789abcdef')
on conflict (key_id) do update set secret = excluded.secret;
set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.throws_ok(
  $$ select public.rpc_request_family_deletion_v1(
       'c2000000-0000-0000-0000-000000000001', 'Winslow household') $$,
  'PT404', 'NOT_FOUND',
  'someone outside the family cannot learn it exists, let alone delete it');

set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.throws_ok(
  $$ select public.rpc_request_family_deletion_v1(
       'c2000000-0000-0000-0000-000000000001', 'Winslow household') $$,
  'PT403', 'FORBIDDEN',
  'a parent may run the household but not delete it');

set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.throws_ok(
  $$ select public.rpc_request_family_deletion_v1(
       'c2000000-0000-0000-0000-000000000001', 'Winslow house') $$,
  'PT400', 'CONFIRMATION_MISMATCH',
  'a partial name is not the confirmation the form asks for');

reset role;

select extensions.is(
  (select deletion_state from public.families where id = 'c2000000-0000-0000-0000-000000000001'),
  'active',
  'a refused confirmation leaves the family active');

select extensions.is(
  (select count(*)::int from public.deletion_jobs
    where family_id = 'c2000000-0000-0000-0000-000000000001'),
  0,
  'a refused confirmation queues nothing');

select extensions.is(
  (select count(*)::int from public.device_events
    where family_id = 'c2000000-0000-0000-0000-000000000001'),
  2,
  'refusal did not touch the events');

-- ---------------------------------------------------------------------------
-- The real request
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000001","role":"authenticated"}';

-- Case and surrounding space are what a keyboard does; the name is still the name.
select public.rpc_request_family_deletion_v1(
  'c2000000-0000-0000-0000-000000000001', '  winslow HOUSEHOLD ') as first_request \gset

select extensions.is(
  (:'first_request'::jsonb ->> 'already_requested')::boolean,
  false,
  'the fold accepts case and surrounding space');

select extensions.is(
  length(:'first_request'::jsonb ->> 'receipt_code'),
  64,
  'the receipt address is 32 random bytes of hex, handed out at request time');

select public.rpc_request_family_deletion_v1(
  'c2000000-0000-0000-0000-000000000001', 'Winslow household') as second_request \gset

select extensions.is(
  (:'second_request'::jsonb ->> 'already_requested')::boolean,
  true,
  'asking again returns the same job instead of queueing a second');

select extensions.is(
  :'first_request'::jsonb ->> 'receipt_code',
  :'second_request'::jsonb ->> 'receipt_code',
  'the second ask is given the same receipt address as the first');

reset role;

select extensions.is(
  (select deletion_state from public.families where id = 'c2000000-0000-0000-0000-000000000001'),
  'pending_deletion',
  'the family is marked as closing');

select extensions.is(
  (select enrollment_state from public.devices where id = 'c3000000-0000-0000-0000-000000000001'),
  'revoked',
  'every phone stops reporting the moment deletion is asked for');

select extensions.ok(
  exists (
    select 1 from public.audit_log
    where family_id = 'c2000000-0000-0000-0000-000000000001'
      and action = 'FAMILY_DELETION_REQUESTED'
      and actor_id = 'c1000000-0000-0000-0000-000000000001'
  ),
  'the request is in the chain it is about to close');

select extensions.is(
  (select count(*)::int from public.deletion_jobs
    where family_id = 'c2000000-0000-0000-0000-000000000001'),
  1,
  'two requests produced one job');

-- ---------------------------------------------------------------------------
-- The append-only rule still bites outside a job
-- ---------------------------------------------------------------------------
select extensions.throws_ok(
  $$ delete from public.audit_log
      where family_id = 'c2000000-0000-0000-0000-000000000001' $$,
  'PT403', 'APPEND_ONLY',
  'no job is running, so the session marker alone cannot wipe the chain');

-- ---------------------------------------------------------------------------
-- The purge
-- ---------------------------------------------------------------------------
select public.job_process_deletions_v1() as job_result \gset

select extensions.is(
  (:'job_result'::jsonb ->> 'completed')::int,
  1,
  'the cron entry point processes the queued family');

select extensions.is(
  (select count(*)::int from public.families where id = 'c2000000-0000-0000-0000-000000000001'),
  0,
  'the family row is gone');

select extensions.is(
  (select count(*)::int from public.device_events
    where family_id = 'c2000000-0000-0000-0000-000000000001'),
  0,
  'its events are gone');

select extensions.is(
  (select count(*)::int from public.archived_device_events
    where family_id = 'c2000000-0000-0000-0000-000000000001'),
  0,
  'its archived events are gone');

select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'c2000000-0000-0000-0000-000000000001'),
  0,
  'the audit rows that named the family are gone');

select extensions.is(
  (select count(*)::int from public.family_chain
    where family_id = 'c2000000-0000-0000-0000-000000000001'),
  0,
  'the chain head is gone with them');

select extensions.is(
  (select count(*)::int from public.users where id = 'c1000000-0000-0000-0000-000000000004'),
  0,
  'the child''s device identity row goes with the family');

select extensions.is(
  (select count(*)::int from public.users where id = 'c1000000-0000-0000-0000-000000000001'),
  1,
  'the parent''s account survives — deleting a family is not deleting an account');

select extensions.is(
  (select count(*)::int from public.family_memberships
    where family_id = 'c2000000-0000-0000-0000-000000000001'),
  0,
  'memberships are gone');

select extensions.is(
  (select count(*)::int from public.permission_consents
    where family_id = 'c2000000-0000-0000-0000-000000000001'),
  0,
  'consents are gone');

select extensions.is(
  (select count(*)::int from public.devices
    where family_id = 'c2000000-0000-0000-0000-000000000001'),
  0,
  'devices are gone');

-- Isolation: the neighbour is untouched, down to its own audit entry.
select extensions.is(
  (select count(*)::int from public.families where id = 'c2000000-0000-0000-0000-000000000002'),
  1,
  'a different family is not collateral');

select extensions.is(
  (select count(*)::int from public.device_events
    where family_id = 'c2000000-0000-0000-0000-000000000002'),
  1,
  'a different family keeps its events');

select extensions.is(
  (select count(*)::int from public.audit_log
    where family_id = 'c2000000-0000-0000-0000-000000000002'),
  1,
  'a different family keeps its chain');

select extensions.is(
  (select state from public.deletion_jobs where receipt_code = :'first_request'::jsonb ->> 'receipt_code'),
  'done',
  'the job records that it finished');

select extensions.ok(
  (select family_id is null from public.deletion_jobs
    where receipt_code = :'first_request'::jsonb ->> 'receipt_code'),
  'the finished job holds no pointer to the deleted family');

-- ---------------------------------------------------------------------------
-- The receipt
-- ---------------------------------------------------------------------------
create temporary table receipt_response as
select public.rpc_deletion_receipt_v1(
  :'first_request'::jsonb ->> 'receipt_code') as body;

select extensions.is(
  (select (body ->> 'valid')::boolean from receipt_response),
  true,
  'the receipt verifies against the host key');

select extensions.is(
  (select (body -> 'receipt' -> 'counts' ->> 'devices')::int from receipt_response),
  1,
  'the receipt counts what was removed');

select extensions.is(
  (select (body -> 'receipt' -> 'counts' ->> 'device_events')::int from receipt_response),
  2,
  'the receipt counts the events');

select extensions.is(
  (select (body -> 'receipt' -> 'audit' ->> 'entries')::int from receipt_response),
  3,
  'the receipt states how long the chain was when it closed');

select extensions.ok(
  (select (body -> 'receipt' ->> 'family_fingerprint') ~ '^[0-9a-f]{64}$'
      and position('c2000000-0000-0000-0000-000000000001' in body::text) = 0
   from receipt_response),
  'the receipt carries a one-way fingerprint and no family id');

select extensions.throws_ok(
  $$ select public.rpc_deletion_receipt_v1(repeat('f', 64)) $$,
  'PT404', 'NOT_FOUND',
  'a code nobody was given finds nothing');

-- ---------------------------------------------------------------------------
-- The purge must not depend on a table no migration creates
-- ---------------------------------------------------------------------------
-- An early build had a `provisioning_tokens` table that no migration has ever created or
-- dropped, so it is not in this migration set and a purge must not list it. Rather than
-- guard one phantom, this case renames a real counted table away and asserts the purge
-- still completes and reports it as absent rather than as zero rows. Second family, so the
-- first one's receipt stays a clean fixture.
insert into auth.users (id, email) values
  ('c1000000-0000-0000-0000-000000000006', 'second-owner@example.test');
insert into public.users (id, display_name) values
  ('c1000000-0000-0000-0000-000000000006', 'Second Owner');
insert into public.families (id, name, created_by) values
  ('c2000000-0000-0000-0000-000000000003', 'Second household',
   'c1000000-0000-0000-0000-000000000006');
insert into public.family_memberships (family_id, user_id, role, status) values
  ('c2000000-0000-0000-0000-000000000003', 'c1000000-0000-0000-0000-000000000006', 'owner', 'active');
insert into public.devices (
  id, family_id, nickname, public_key_pem, key_fingerprint, enrollment_state
) values ('c3000000-0000-0000-0000-000000000003', 'c2000000-0000-0000-0000-000000000003',
          'Second phone', 'key-c', 'fp-c', 'active');
select public.append_audit(
  'c2000000-0000-0000-0000-000000000003', 'user',
  'c1000000-0000-0000-0000-000000000006', 'TEST_SECOND', 'family',
  'c2000000-0000-0000-0000-000000000003', '{}'::jsonb);

set local role authenticated;
set local request.jwt.claims = '{"sub":"c1000000-0000-0000-0000-000000000006","role":"authenticated"}';
select public.rpc_request_family_deletion_v1(
  'c2000000-0000-0000-0000-000000000003', 'Second household') as second_request \gset
reset role;

-- A counted table that does not exist. The purge has to complete anyway.
alter table public.push_endpoints rename to push_endpoints_missing;

select public.job_process_deletions_v1() as second_job_result \gset

select extensions.is(
  (:'second_job_result'::jsonb ->> 'completed')::int,
  1,
  'the purge completes when a table in its count list is absent');

select extensions.is(
  (select count(*)::int from public.families where id = 'c2000000-0000-0000-0000-000000000003'),
  0,
  '…and that family is deleted');

select extensions.ok(
  (select not exists (
     select 1 from jsonb_object_keys(:'second_job_result'::jsonb -> 'counts') k
     where k = 'push_endpoints')),
  'a table that is not there is reported as absent rather than counted');

select extensions.ok(
  (select not exists (
     select 1 from jsonb_object_keys(:'second_job_result'::jsonb -> 'counts') k
     where k = 'provisioning_tokens')),
  'the receipt never counts a table this migration set does not define');

alter table public.push_endpoints_missing rename to push_endpoints;

-- Tampering is visible, which is the whole point of signing it.
update public.deletion_receipts
   set payload = replace(payload, '"devices": 1', '"devices": 0');

select extensions.is(
  (public.rpc_deletion_receipt_v1(
     :'first_request'::jsonb ->> 'receipt_code') ->> 'valid')::boolean,
  false,
  'an edited receipt no longer verifies');

rollback;
