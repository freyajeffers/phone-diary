-- 64 — Wave S0-2A1: the v2 envelope's storage, publication and delivery
-- pgTAP: run with `npx supabase test db`
--
-- The Edge Function decides the version and signs the bytes; it cannot store
-- them. This file is about the other half: a v2 signature is kept, published
-- only against the row it was bound to, refused for a phone that cannot verify
-- it, and delivered to the phone unchanged.
--
-- The envelopes here are built with `jsonb_build_object`, so their key order is
-- jsonb's, not RFC 8785's. That is deliberate: Postgres does not verify the
-- signature (it has no Ed25519), it only reads the bound fields, and the byte
-- exactness of the canonical form is proven in
-- `supabase/functions/sign-policy/envelope_test.mjs`. What this file proves is
-- that the database refuses every payload whose *fields* disagree with the row
-- it is about to write.
begin;

create extension if not exists pgtap with schema extensions;

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- fixtures: one household, one phone, one parent, one viewer, one active key
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('e1000000-0000-0000-0000-000000000001'),
  ('e1000000-0000-0000-0000-000000000002'),
  ('e1000000-0000-0000-0000-000000000003'),
  ('e1000000-0000-0000-0000-000000000004');

insert into public.users (id, display_name) values
  ('e1000000-0000-0000-0000-000000000001', 'Parent S2A1'),
  ('e1000000-0000-0000-0000-000000000002', 'Phone S2A1'),
  ('e1000000-0000-0000-0000-000000000003', 'Viewer S2A1'),
  ('e1000000-0000-0000-0000-000000000004', 'Stranger S2A1');

insert into public.families (id, name, created_by, timezone) values
  ('e2000000-0000-0000-0000-00000000000a', 'House S2A1',
   'e1000000-0000-0000-0000-000000000001', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('e2000000-0000-0000-0000-00000000000a', 'e1000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('e2000000-0000-0000-0000-00000000000a', 'e1000000-0000-0000-0000-000000000003', 'viewer', 'active');

insert into public.devices (
  id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('e3000000-0000-0000-0000-00000000000a', 'e2000000-0000-0000-0000-00000000000a',
        'e1000000-0000-0000-0000-000000000002', 'Phone S2A1', 'key-s2a1', 'fp-s2a1', 'active');

insert into public.signing_keys (key_id, public_key_pem, status)
values ('s2a1-key', 'pem-s2a1', 'active');

-- A body the policy validator accepts, in the shape every other suite uses.
create function pg_temp.v1_body() returns jsonb language sql immutable as $$
  select '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]}}'::jsonb
$$;

-- Base64 of <tag || NUL || envelope>, which is what sign-policy transports.
create function pg_temp.payload(p_tag text, p_envelope jsonb) returns text
language sql immutable as $$
  select encode(
    convert_to(p_tag, 'UTF8') || '\x00'::bytea || convert_to(p_envelope::text, 'UTF8'),
    'base64')
$$;

create function pg_temp.sha256_hex(p_base64 text) returns text
language sql immutable as $$
  select encode(extensions.digest(decode(p_base64, 'base64'), 'sha256'), 'hex')
$$;

-- The v2 policy envelope for this device, revision and body.
create function pg_temp.policy_envelope(
  p_device uuid,
  p_family uuid,
  p_revision integer,
  p_body jsonb,
  p_key text,
  p_issued_at timestamptz default now()
) returns jsonb language sql immutable as $$
  select jsonb_build_object(
    'body_sha256', encode(extensions.digest(p_body::text, 'sha256'), 'hex'),
    'device_id', p_device,
    'envelope_version', 2,
    'family_id', p_family,
    'issued_at', to_char(p_issued_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
    'policy_version', p_revision,
    'signing_key_id', p_key)
$$;

select extensions.plan(49);

-- ---------------------------------------------------------------------------
-- §1 the columns exist and hold one coherent story
-- ---------------------------------------------------------------------------
select extensions.has_column(
  'public', 'policy_revisions', 'envelope_version',
  'policy_revisions records which envelope version a revision was signed with');
select extensions.has_column(
  'public', 'policy_revisions', 'signed_payload',
  'and the exact bytes a v2 signature covers');

select extensions.col_not_null(
  'public', 'policy_revisions', 'envelope_version', 'the version is never unknown');
select extensions.throws_ok(
  $$insert into public.policy_revisions (
      policy_id, family_id, device_id, revision, body, envelope, body_sha256, signature,
      signing_key_id, published_by, envelope_version)
    values ('e6000000-0000-0000-0000-000000000001', 'e2000000-0000-0000-0000-00000000000a',
            'e3000000-0000-0000-0000-00000000000a', 9, '{}'::jsonb, '{}'::jsonb, repeat('a', 64),
            'sig', 's2a1-key', 'e1000000-0000-0000-0000-000000000001', 3)$$,
  '23514', null,
  'a version that does not exist cannot be stored');

select extensions.throws_ok(
  $$insert into public.policy_revisions (
      policy_id, family_id, device_id, revision, body, envelope, body_sha256, signature,
      signing_key_id, published_by, envelope_version)
    values ('e6000000-0000-0000-0000-000000000001', 'e2000000-0000-0000-0000-00000000000a',
            'e3000000-0000-0000-0000-00000000000a', 9, '{}'::jsonb, '{}'::jsonb, repeat('a', 64),
            'sig', 's2a1-key', 'e1000000-0000-0000-0000-000000000001', 2)$$,
  '23514', null,
  'a v2 row without its signed bytes cannot exist');

select extensions.throws_ok(
  $$insert into public.policy_revisions (
      policy_id, family_id, device_id, revision, body, envelope, body_sha256, signature,
      signing_key_id, published_by, envelope_version, signed_payload)
    values ('e6000000-0000-0000-0000-000000000001', 'e2000000-0000-0000-0000-00000000000a',
            'e3000000-0000-0000-0000-00000000000a', 9, '{}'::jsonb, '{}'::jsonb, repeat('a', 64),
            'sig', 's2a1-key', 'e1000000-0000-0000-0000-000000000001', 1, 'payload')$$,
  '23514', null,
  'and a v1 row cannot claim to carry them');

-- ---------------------------------------------------------------------------
-- §2 what the signing function is allowed to know
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims =
  '{"sub":"e1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  (public.rpc_signing_context_v1('e3000000-0000-0000-0000-00000000000a') ->> 'family_id'),
  'e2000000-0000-0000-0000-00000000000a',
  'the signing context names the phone''s household');

select extensions.is(
  (public.rpc_signing_context_v1('e3000000-0000-0000-0000-00000000000a') ->> 'signing_key_id'),
  's2a1-key',
  'and the key the database considers active');

select extensions.is(
  (public.rpc_signing_context_v1('e3000000-0000-0000-0000-00000000000a') ->> 'current_revision')::int,
  0,
  'a phone with no policy is at revision zero');

select extensions.is(
  (public.rpc_signing_context_v1('e3000000-0000-0000-0000-00000000000a') -> 'envelope_v2')::text,
  'false',
  'and has not advertised envelope v2');

select extensions.is(
  (public.rpc_signing_context_v1('e3000000-0000-0000-0000-00000000000a') -> 'split_custody_latched')::text,
  'false',
  'with no parent keys, custody is not latched');

set local request.jwt.claims =
  '{"sub":"e1000000-0000-0000-0000-000000000003","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_signing_context_v1('e3000000-0000-0000-0000-00000000000a')$$,
  'PT403', null,
  'a viewer may not read the signing context');

set local request.jwt.claims =
  '{"sub":"e1000000-0000-0000-0000-000000000004","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_signing_context_v1('e3000000-0000-0000-0000-00000000000a')$$,
  'PT404', null,
  'and a stranger is told the family does not exist, not that it exists and is closed');

-- ---------------------------------------------------------------------------
-- §3 a v1 publish is unchanged
-- ---------------------------------------------------------------------------
set local request.jwt.claims =
  '{"sub":"e1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  (public.rpc_publish_policy_v1(
     'e3000000-0000-0000-0000-00000000000a', 0, pg_temp.v1_body(),
     'signature-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', 's2a1-key'
   )) ->> 'envelope_version',
  '1',
  'a v1 publish reports v1');

select extensions.is(
  (select envelope_version::int from public.policy_revisions
    where device_id = 'e3000000-0000-0000-0000-00000000000a' and revision = 1),
  1,
  'and stores it as v1');

select extensions.ok(
  (select signed_payload is null from public.policy_revisions
    where device_id = 'e3000000-0000-0000-0000-00000000000a' and revision = 1),
  'with no signed payload, because the signature covers the body text');

select extensions.is(
  (select envelope ->> 'envelope_version' from public.policy_revisions
    where device_id = 'e3000000-0000-0000-0000-00000000000a' and revision = 1),
  '1',
  'the envelope itself says which version it is');

select extensions.is(
  (select count(*)::int from public.audit_log
    where action = 'PUBLISH_POLICY'
      and target_id = 'e3000000-0000-0000-0000-00000000000a'
      and detail ->> 'envelope_version' = '1'),
  1,
  'and the audit row records the version that was published');

-- The phone's own view, which is what a v1 client keeps reading.
set local request.jwt.claims =
  '{"sub":"e1000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.is(
  (public.rpc_fetch_policy_v1() ->> 'envelope_version')::int,
  1,
  'a v1 phone fetches envelope_version 1');

select extensions.is(
  (public.rpc_fetch_policy_v1() -> 'signed_payload')::text,
  'null',
  'and no signed payload to misinterpret');

select extensions.is(
  (public.rpc_fetch_policy_v1() ->> 'canonical'),
  pg_temp.v1_body()::text,
  'the canonical form is still the body text a v1 phone verifies');

-- ---------------------------------------------------------------------------
-- §4 v2 publication
-- ---------------------------------------------------------------------------
-- The phone's own report is what makes v2 legal for it.
select extensions.is(
  (public.rpc_report_capabilities_v1(
     '[{"capability":"envelope_v2","state":"granted"}]'::jsonb) ->> 'reported')::int,
  1,
  'a phone may report that it verifies v2 envelopes');

set local request.jwt.claims =
  '{"sub":"e1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  (public.rpc_signing_context_v1('e3000000-0000-0000-0000-00000000000a') -> 'envelope_v2')::text,
  'true',
  'and the next signing context carries the capability');

-- The publication is bound to the row being written: each case below changes
-- exactly one bound field and expects the refusal.
-- wrong device
select extensions.throws_ok(
  format($$select public.rpc_publish_policy_v2(
    'e3000000-0000-0000-0000-00000000000a', 1, %L, 'signature-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
    's2a1-key', 2,
    pg_temp.payload('PD_POLICY_V1', pg_temp.policy_envelope(
      'e3000000-0000-0000-0000-00000000000b', 'e2000000-0000-0000-0000-00000000000a', 2, %L, 's2a1-key')))$$,
    pg_temp.v1_body(), pg_temp.v1_body()),
  'PT400', null,
  'a payload bound to another device is refused');

-- wrong family
select extensions.throws_ok(
  format($$select public.rpc_publish_policy_v2(
    'e3000000-0000-0000-0000-00000000000a', 1, %L, 'signature-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
    's2a1-key', 2,
    pg_temp.payload('PD_POLICY_V1', pg_temp.policy_envelope(
      'e3000000-0000-0000-0000-00000000000a', 'e2000000-0000-0000-0000-00000000000b', 2, %L, 's2a1-key')))$$,
    pg_temp.v1_body(), pg_temp.v1_body()),
  'PT400', null,
  'a payload bound to another household is refused');

-- wrong body
select extensions.throws_ok(
  format($$select public.rpc_publish_policy_v2(
    'e3000000-0000-0000-0000-00000000000a', 1, %L, 'signature-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
    's2a1-key', 2,
    pg_temp.payload('PD_POLICY_V1', pg_temp.policy_envelope(
      'e3000000-0000-0000-0000-00000000000a', 'e2000000-0000-0000-0000-00000000000a', 2,
      '{"rules":{"apps":["com.other"]}}'::jsonb, 's2a1-key')))$$,
    pg_temp.v1_body()),
  'PT400', null,
  'a payload that signs a different body is refused');

-- wrong revision
select extensions.throws_ok(
  format($$select public.rpc_publish_policy_v2(
    'e3000000-0000-0000-0000-00000000000a', 1, %L, 'signature-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
    's2a1-key', 2,
    pg_temp.payload('PD_POLICY_V1', pg_temp.policy_envelope(
      'e3000000-0000-0000-0000-00000000000a', 'e2000000-0000-0000-0000-00000000000a', 7, %L, 's2a1-key')))$$,
    pg_temp.v1_body(), pg_temp.v1_body()),
  'PT400', null,
  'a payload signed for another revision is refused');

-- wrong key
select extensions.throws_ok(
  format($$select public.rpc_publish_policy_v2(
    'e3000000-0000-0000-0000-00000000000a', 1, %L, 'signature-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
    's2a1-key', 2,
    pg_temp.payload('PD_POLICY_V1', pg_temp.policy_envelope(
      'e3000000-0000-0000-0000-00000000000a', 'e2000000-0000-0000-0000-00000000000a', 2, %L, 'other-key')))$$,
    pg_temp.v1_body(), pg_temp.v1_body()),
  'PT400', null,
  'a payload signed by another key is refused');

-- a stale envelope
select extensions.throws_ok(
  format($$select public.rpc_publish_policy_v2(
    'e3000000-0000-0000-0000-00000000000a', 1, %L, 'signature-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
    's2a1-key', 2,
    pg_temp.payload('PD_POLICY_V1', pg_temp.policy_envelope(
      'e3000000-0000-0000-0000-00000000000a', 'e2000000-0000-0000-0000-00000000000a', 2, %L, 's2a1-key',
      now() - interval '1 hour')))$$,
    pg_temp.v1_body(), pg_temp.v1_body()),
  'PT400', null,
  'a signature older than the publication window is refused');

-- the wrong tag
select extensions.throws_ok(
  format($$select public.rpc_publish_policy_v2(
    'e3000000-0000-0000-0000-00000000000a', 1, %L, 'signature-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
    's2a1-key', 2,
    pg_temp.payload('PD_UNENROLL_V1', pg_temp.policy_envelope(
      'e3000000-0000-0000-0000-00000000000a', 'e2000000-0000-0000-0000-00000000000a', 2, %L, 's2a1-key')))$$,
    pg_temp.v1_body(), pg_temp.v1_body()),
  'PT400', null,
  'a payload carrying the unenrollment tag is not a policy');

-- not base64 at all
select extensions.throws_ok(
  format($$select public.rpc_publish_policy_v2(
    'e3000000-0000-0000-0000-00000000000a', 1, %L, 'signature-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
    's2a1-key', 2, 'not base64 !!')$$, pg_temp.v1_body()),
  'PT400', null,
  'a payload that is not base64 is refused');

-- and the version argument cannot be 1 on this entry point
select extensions.throws_ok(
  format($$select public.rpc_publish_policy_v2(
    'e3000000-0000-0000-0000-00000000000a', 1, %L, 'signature-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
    's2a1-key', 1, pg_temp.payload('PD_POLICY_V1', pg_temp.policy_envelope(
      'e3000000-0000-0000-0000-00000000000a', 'e2000000-0000-0000-0000-00000000000a', 2, %L, 's2a1-key')))$$,
    pg_temp.v1_body(), pg_temp.v1_body()),
  'PT400', null,
  'the v2 entry point publishes v2 only');

-- The good one.
select extensions.is(
  (public.rpc_publish_policy_v2(
     'e3000000-0000-0000-0000-00000000000a', 1, pg_temp.v1_body(),
     'signature-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb', 's2a1-key', 2,
     pg_temp.payload('PD_POLICY_V1', pg_temp.policy_envelope(
       'e3000000-0000-0000-0000-00000000000a', 'e2000000-0000-0000-0000-00000000000a', 2,
       pg_temp.v1_body(), 's2a1-key'))
   )) ->> 'revision',
  '2',
  'a correctly bound v2 payload publishes revision 2');

select extensions.is(
  (select envelope_version::int from public.policy_revisions
    where device_id = 'e3000000-0000-0000-0000-00000000000a' and revision = 2),
  2,
  'and the row is a v2 row');

-- The tag ends in a NUL, so it cannot be read as text; it is compared as bytes.
select extensions.is(
  (select substring(decode(signed_payload, 'base64') from 1
                   for octet_length(convert_to('PD_POLICY_V1', 'UTF8')) + 1)
          = convert_to('PD_POLICY_V1', 'UTF8') || '\x00'::bytea
     from public.policy_revisions
    where device_id = 'e3000000-0000-0000-0000-00000000000a' and revision = 2),
  true,
  'the stored bytes keep their domain tag');

select extensions.is(
  (select envelope ->> 'issued_at' from public.policy_revisions
    where device_id = 'e3000000-0000-0000-0000-00000000000a' and revision = 2),
  (select convert_from(substring(decode(signed_payload, 'base64')
                                from octet_length(convert_to('PD_POLICY_V1', 'UTF8')) + 2),
                       'UTF8')::jsonb ->> 'issued_at'
     from public.policy_revisions
    where device_id = 'e3000000-0000-0000-0000-00000000000a' and revision = 2),
  'the outer envelope carries the exact issued_at that was signed');

-- The phone fetches the bytes that were signed, not a reconstruction.
set local request.jwt.claims =
  '{"sub":"e1000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.is(
  (public.rpc_fetch_policy_v1() ->> 'envelope_version')::int,
  2,
  'the phone is told the revision is v2');

select extensions.is(
  public.rpc_fetch_policy_v1() ->> 'signed_payload',
  (select signed_payload from public.policy_revisions
    where device_id = 'e3000000-0000-0000-0000-00000000000a' and revision = 2),
  'and receives the exact bytes the signature covers');

select extensions.is(
  (public.rpc_fetch_policy_v1() ->> 'canonical'),
  pg_temp.v1_body()::text,
  'while the body it applies is still delivered separately');

set local request.jwt.claims =
  '{"sub":"e1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  (select count(*)::int from public.audit_log
    where action = 'PUBLISH_POLICY'
      and target_id = 'e3000000-0000-0000-0000-00000000000a'
      and detail ->> 'envelope_version' = '2'),
  1,
  'and the audit row records that a v2 revision was published');

-- ---------------------------------------------------------------------------
-- §5 the unenrollment queue accepts a v2 authorization
-- ---------------------------------------------------------------------------
create function pg_temp.unenroll_payload(
  p_device uuid, p_family uuid, p_command uuid, p_tag text default 'PD_UNENROLL_V1')
returns text language plpgsql as $$
declare
  a jsonb;
begin
  a := public.rpc_prepare_unenroll_v1(
    p_device, p_command, 'unenroll_device_owner', 600);
  return pg_temp.payload(p_tag, jsonb_build_object(
    'command_id', p_command,
    'device_id', p_device,
    'device_key_fingerprint', a ->> 'device_key_fingerprint',
    'envelope_version', 2,
    'expires_at', to_char((a ->> 'expires_at')::timestamptz at time zone 'UTC',
                          'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
    'family_id', p_family,
    'kind', 'unenroll_device_owner',
    'policy_key_id', a ->> 'policy_key_id',
    'policy_revision', (a ->> 'policy_revision')::int));
end;
$$;

-- Each authorization is built once and reused: `rpc_prepare_unenroll_v1` stamps
-- `clock_timestamp()`, so calling it twice for one command would produce two
-- envelopes a millisecond apart and the hash check would be about timing.
create temp table s2a1_unenroll as
select v.command_id, v.tag, p.payload
from (values
  ('e7000000-0000-0000-0000-000000000001'::uuid, 'e2000000-0000-0000-0000-00000000000a'::uuid,
   'PD_POLICY_V1'::text),
  ('e7000000-0000-0000-0000-000000000002'::uuid, 'e2000000-0000-0000-0000-00000000000b'::uuid,
   'PD_UNENROLL_V1'::text),
  ('e7000000-0000-0000-0000-000000000003'::uuid, 'e2000000-0000-0000-0000-00000000000a'::uuid,
   'PD_UNENROLL_V1'::text)
) as v(command_id, family_id, tag)
cross join lateral (
  select pg_temp.unenroll_payload(
    'e3000000-0000-0000-0000-00000000000a', v.family_id, v.command_id, v.tag) as payload
) as p;
alter table s2a1_unenroll add column sha text;
update s2a1_unenroll set sha = pg_temp.sha256_hex(payload);

select extensions.throws_ok(
  format($$select public.rpc_issue_command_v1(
     'e3000000-0000-0000-0000-00000000000a', 'unenroll_device_owner',
     jsonb_build_object('authorization', jsonb_build_object(
       'key_id', 's2a1-key', 'signature', repeat('c', 64),
       'sha256', u.sha,
       'envelope_version', 2, 'domain', 'PD_UNENROLL_V1',
       'signed_payload', u.payload)),
     600, u.command_id)
   from s2a1_unenroll u where u.command_id = %L$$,
    'e7000000-0000-0000-0000-000000000001'),
  'PT400', null,
  'a v2 authorization carrying the policy tag is refused');

select extensions.throws_ok(
  format($$select public.rpc_issue_command_v1(
     'e3000000-0000-0000-0000-00000000000a', 'unenroll_device_owner',
     jsonb_build_object('authorization', jsonb_build_object(
       'key_id', 's2a1-key', 'signature', repeat('c', 64),
       'sha256', u.sha,
       'envelope_version', 2, 'domain', 'PD_UNENROLL_V1',
       'signed_payload', u.payload)),
     600, u.command_id)
   from s2a1_unenroll u where u.command_id = %L$$,
    'e7000000-0000-0000-0000-000000000002'),
  'PT400', null,
  'a v2 authorization bound to another household is refused');

select extensions.is(
  (select public.rpc_issue_command_v1(
     'e3000000-0000-0000-0000-00000000000a', 'unenroll_device_owner',
     jsonb_build_object('authorization', jsonb_build_object(
       'key_id', 's2a1-key', 'signature', repeat('c', 64),
       'sha256', u.sha,
       'envelope_version', 2, 'domain', 'PD_UNENROLL_V1',
       'signed_payload', u.payload)),
     600, u.command_id) ->> 'state'
   from s2a1_unenroll u where u.command_id = 'e7000000-0000-0000-0000-000000000003'),
  'queued',
  'a correctly bound v2 authorization queues the unenrollment');

select extensions.is(
  (select count(*)::int from public.commands
    where id = 'e7000000-0000-0000-0000-000000000003'
      and kind = 'unenroll_device_owner'),
  1,
  'and the command exists once');

select extensions.is(
  (select detail ->> 'envelope_version' from public.audit_log
    where action = 'ISSUE_COMMAND'
      and target_id = 'e3000000-0000-0000-0000-00000000000a'
      and detail ->> 'command_id' = 'e7000000-0000-0000-0000-000000000003'),
  '2',
  'with the envelope version recorded in the audit chain');

-- ---------------------------------------------------------------------------
-- §6 the capability list stays closed, and the doors stay narrow
-- ---------------------------------------------------------------------------
set local request.jwt.claims =
  '{"sub":"e1000000-0000-0000-0000-000000000002","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_report_capabilities_v1('[{"capability":"not_a_thing","state":"granted"}]'::jsonb)$$,
  'PT400', null,
  'an unknown capability still refuses the whole report');

reset role;

select extensions.ok(
  not has_function_privilege('authenticated',
    'public.pd_publish_policy(uuid,integer,jsonb,text,text,integer,text)', 'execute'),
  'the internal publish body is not callable by an API role');

select extensions.ok(
  not has_function_privilege('anon',
    'public.rpc_publish_policy_v2(uuid,integer,jsonb,text,text,integer,text)', 'execute'),
  'and an anonymous caller cannot publish');

select extensions.ok(
  has_function_privilege('authenticated',
    'public.rpc_publish_policy_v2(uuid,integer,jsonb,text,text,integer,text)', 'execute'),
  'an authenticated parent can');

select * from extensions.finish();
