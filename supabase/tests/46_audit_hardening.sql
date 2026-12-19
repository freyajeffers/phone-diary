-- 46 — audit-chain mutation protection, authorization, and request metadata
-- pgTAP: run with `npx supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(12);

insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('22222222-2222-2222-2222-222222222222');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Owner'),
  ('22222222-2222-2222-2222-222222222222', 'Outsider');

insert into public.families (id, name, created_by)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Audit family',
        '11111111-1111-1111-1111-111111111111');

insert into public.family_memberships (family_id, user_id, role, status)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '11111111-1111-1111-1111-111111111111', 'owner', 'active');

insert into public.devices (
  id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state
) values (
  'dddddddd-dddd-dddd-dddd-dddddddddddd',
  'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
  '11111111-1111-1111-1111-111111111111',
  'Audit device', 'key-audit', 'fp-audit', 'active'
);

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- The first append supplies both request metadata headers.
set local request.headers =
  '{"x-request-id":"request-abc","cf-connecting-ip":"203.0.113.7"}';

select public.append_audit(
  'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
  'user',
  '11111111-1111-1111-1111-111111111111',
  'TEST_REQUEST_METADATA',
  'family',
  'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
  '{"case":"primary"}'::jsonb
) as entry_hash
into temporary table first_append;

create temporary table audit_target as
select id
from public.audit_log
where action = 'TEST_REQUEST_METADATA';

select extensions.throws_ok(
  $$delete from public.audit_log where id = (select id from audit_target)$$,
  'PT403',
  null,
  'audit rows cannot be deleted');

select extensions.throws_ok(
  $$update public.audit_log set detail = '{"tampered":true}'::jsonb
    where id = (select id from audit_target)$$,
  'PT403',
  null,
  'audit rows cannot be updated');

-- An authenticated caller outside the family cannot verify either chain.
set local role authenticated;
set local request.jwt.claims =
  '{"sub":"22222222-2222-2222-2222-222222222222","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.verify_audit_chain('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa')$$,
  'PT404',
  null,
  'an outsider cannot verify the family audit chain');

select extensions.throws_ok(
  $$select public.verify_device_chain('dddddddd-dddd-dddd-dddd-dddddddddddd')$$,
  'PT404',
  null,
  'an outsider cannot verify the device chain');

set local request.jwt.claims =
  '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  (public.verify_audit_chain('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa')) ->> 'broken',
  '0',
  'an owner can verify an intact audit chain');

select extensions.is(
  (public.verify_audit_chain('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa')) ->> 'entries',
  '1',
  'the audit verification reports the stored entry');

select extensions.is(
  (public.verify_device_chain('dddddddd-dddd-dddd-dddd-dddddddddddd')) ->> 'broken',
  '0',
  'an owner can verify an intact device chain');

select extensions.is(
  (public.verify_device_chain('dddddddd-dddd-dddd-dddd-dddddddddddd')) ->> 'entries',
  '0',
  'the empty device chain reports zero entries');

select extensions.is(
  (select request_id from public.audit_log
   where action = 'TEST_REQUEST_METADATA'),
  'request-abc',
  'x-request-id is recorded on the audit row');

select extensions.is(
  (select encode(ip_hash, 'hex') from public.audit_log
   where action = 'TEST_REQUEST_METADATA'),
  encode(extensions.digest('203.0.113.7', 'sha256'), 'hex'),
  'the client IP is stored only as a sha256 digest');

-- cf-ray is the fallback request identifier when x-request-id is absent.
reset role;
set local request.headers =
  '{"cf-ray":"ray-42","x-real-ip":"198.51.100.8"}';

select public.append_audit(
  'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
  'system',
  null,
  'TEST_CF_RAY_METADATA',
  'family',
  'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
  '{}'::jsonb
);

set local role authenticated;
set local request.jwt.claims =
  '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  (select request_id from public.audit_log where action = 'TEST_CF_RAY_METADATA'),
  'ray-42',
  'cf-ray fills the request identifier fallback');

select extensions.is(
  (select encode(ip_hash, 'hex') from public.audit_log
   where action = 'TEST_CF_RAY_METADATA'),
  encode(extensions.digest('198.51.100.8', 'sha256'), 'hex'),
  'the fallback client IP is hashed too');

select * from extensions.finish();

rollback;
