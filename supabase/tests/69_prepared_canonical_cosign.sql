-- 69 — W12-02C: the parent signs the prepared unenrollment canonical.
--
-- The v2 envelope is a different canonical from the PostgreSQL-rendered
-- authorization. It normalizes expires_at to milliseconds, while the parent
-- signed the exact text returned by rpc_prepare_unenroll_v1. This file keeps a
-- portal-shaped payload around that distinction and proves the queue trigger
-- binds the co-signature to the carried prepared bytes.
--
-- PostgreSQL cannot verify Ed25519 mathematics. The fixture signature is therefore
-- a shape fixture; these assertions cover the digest and semantic bindings that
-- PostgreSQL can verify. Signature mathematics remains in sign-policy and Android
-- tests.
begin;

create extension if not exists pgtap with schema extensions;
grant usage on schema extensions to authenticated;

-- ---------------------------------------------------------------------------
-- fixtures: one latched household, two parent keys, one pinned device policy
-- ---------------------------------------------------------------------------
insert into auth.users (id, email, email_confirmed_at) values
  ('d1000000-0000-0000-0000-000000000001', 'prepared-owner@example.test', now()),
  ('d1000000-0000-0000-0000-000000000002', 'prepared-parent@example.test', now()),
  ('d1000000-0000-0000-0000-000000000003', 'prepared-phone@device.test', null);

insert into public.users (id, display_name)
select id, 'prepared canonical fixture' from auth.users
where id::text like 'd1000000-%';

insert into public.families (id, name, created_by, timezone)
values ('d2000000-0000-0000-0000-000000000001', 'Prepared Canonical House',
        'd1000000-0000-0000-0000-000000000001', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('d2000000-0000-0000-0000-000000000001',
   'd1000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('d2000000-0000-0000-0000-000000000001',
   'd1000000-0000-0000-0000-000000000002', 'parent', 'active');

insert into public.devices (
  id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state, install_id)
values (
  'd3000000-0000-0000-0000-000000000001',
  'd2000000-0000-0000-0000-000000000001',
  'd1000000-0000-0000-0000-000000000003',
  'Prepared canonical phone', 'key-prepared-a', 'fp-prepared-a-0001', 'active',
  'install-prepared-a');

insert into public.signing_keys (key_id, public_key_pem, status)
values ('w12-prepared-key', 'pem-prepared', 'active');

create function pg_temp.pem_a() returns text language sql immutable as $$
  select E'-----BEGIN PUBLIC KEY-----\nMCowBQYDK2VwAyEAw12AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\n-----END PUBLIC KEY-----'
$$;
create function pg_temp.pem_b() returns text language sql immutable as $$
  select E'-----BEGIN PUBLIC KEY-----\nMCowBQYDK2VwAyEAw12BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB\n-----END PUBLIC KEY-----'
$$;
create function pg_temp.v1_body() returns jsonb language sql immutable as $$
  select '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]}}'::jsonb
$$;

set local request.jwt.claims =
  '{"sub":"d1000000-0000-0000-0000-000000000001","role":"authenticated"}';
select public.rpc_register_parent_key_v1(
  'd2000000-0000-0000-0000-000000000001', pg_temp.pem_a(), 'ed25519');

set local request.jwt.claims =
  '{"sub":"d1000000-0000-0000-0000-000000000002","role":"authenticated"}';
select public.rpc_register_parent_key_v1(
  'd2000000-0000-0000-0000-000000000001', pg_temp.pem_b(), 'ed25519');

-- Publish one policy so preparation has a real policy revision to bind.
set local request.jwt.claims =
  '{"sub":"d1000000-0000-0000-0000-000000000001","role":"authenticated"}';
select public.rpc_publish_policy_v3(
  'd3000000-0000-0000-0000-000000000001', 0, pg_temp.v1_body(),
  'signature-prepared', 'w12-prepared-key', 1, null,
  jsonb_build_object(
    'parent_key_id',
      (select k.key_fingerprint from public.family_parent_keys k
        where k.family_id = 'd2000000-0000-0000-0000-000000000001'
          and k.user_id = 'd1000000-0000-0000-0000-000000000002'
          and k.scheme = 'ed25519'),
    'scheme', 'ed25519',
    'signature_b64', repeat('A', 88),
    'challenge_b64url', public.pd_challenge_for(pg_temp.v1_body()::text)));

select extensions.plan(10);

-- ---------------------------------------------------------------------------
-- Build the exact prepared bytes and a different v2 envelope digest.
-- ---------------------------------------------------------------------------
set local request.jwt.claims =
  '{"sub":"d1000000-0000-0000-0000-000000000001","role":"authenticated"}';

create temporary table prepared_unenroll on commit drop as
select v.case_name, v.command_id,
       public.rpc_prepare_unenroll_v1(
         'd3000000-0000-0000-0000-000000000001', v.command_id)::jsonb as prepared
from (values
        ('exact'::text, 'd4000000-0000-0000-0000-000000000001'::uuid),
        ('wrong-command'::text, 'd4000000-0000-0000-0000-000000000002'::uuid),
        ('wrong-device'::text, 'd4000000-0000-0000-0000-000000000003'::uuid),
        ('wrong-kind'::text, 'd4000000-0000-0000-0000-000000000004'::uuid),
        ('wrong-revision'::text, 'd4000000-0000-0000-0000-000000000005'::uuid),
        ('wrong-fingerprint'::text, 'd4000000-0000-0000-0000-000000000006'::uuid)
     ) v(case_name, command_id);

create temporary table prepared_cases on commit drop as
with canonicalized as (
  select p.case_name,
         p.command_id,
         case p.case_name
           when 'wrong-command' then jsonb_set(
             (p.prepared ->> 'canonical')::jsonb,
             '{command_id}', to_jsonb('d4000000-0000-0000-0000-000000000099'::text))::text
           when 'wrong-device' then jsonb_set(
             (p.prepared ->> 'canonical')::jsonb,
             '{device_id}', to_jsonb('d3000000-0000-0000-0000-000000000099'::text))::text
           when 'wrong-kind' then jsonb_set(
             (p.prepared ->> 'canonical')::jsonb,
             '{kind}', to_jsonb('reset_device'::text))::text
           when 'wrong-revision' then jsonb_set(
             (p.prepared ->> 'canonical')::jsonb,
             '{policy_revision}', to_jsonb(2))::text
           when 'wrong-fingerprint' then jsonb_set(
             (p.prepared ->> 'canonical')::jsonb,
             '{device_key_fingerprint}', to_jsonb('fp-wrong-0000'::text))::text
           else p.prepared ->> 'canonical'
         end as prepared_canonical
  from prepared_unenroll p
), envelope_text as (
  select c.*,
         jsonb_build_object(
           'command_id', c.command_id,
           'device_id', 'd3000000-0000-0000-0000-000000000001',
           'device_key_fingerprint', 'fp-prepared-a-0001',
           'envelope_version', 2,
           'expires_at', '2027-01-01T00:00:00.000Z',
           'family_id', 'd2000000-0000-0000-0000-000000000001',
           'kind', 'unenroll_device_owner',
           'policy_key_id', 'w12-prepared-key',
           'policy_revision', 1
         )::text as envelope_canonical
  from canonicalized c
)
select e.case_name,
       e.command_id,
       e.prepared_canonical,
       e.envelope_canonical,
       public.pd_challenge_for(e.prepared_canonical) as challenge_b64url,
       encode(
         extensions.digest(
           convert_to('PD_UNENROLL_V1', 'UTF8') || decode('00', 'hex') ||
           convert_to(e.envelope_canonical, 'UTF8'),
           'sha256'),
         'hex') as envelope_sha256
from envelope_text e;

create function pg_temp.portal_payload(
  p_prepared_canonical text,
  p_envelope_canonical text,
  p_envelope_sha256 text,
  p_challenge_b64url text
) returns jsonb
language sql
immutable
as $$
  select jsonb_build_object(
    'authorization', jsonb_build_object(
      'key_id', 'w12-prepared-key',
      'canonical', p_envelope_canonical,
      'signature', repeat('S', 88),
      'sha256', p_envelope_sha256,
      'envelope_version', 2,
      'domain', 'PD_UNENROLL_V1',
      'signed_payload', encode(
        convert_to('PD_UNENROLL_V1', 'UTF8') || decode('00', 'hex') ||
        convert_to(p_envelope_canonical, 'UTF8'), 'base64'),
      'prepared_canonical', p_prepared_canonical
    ),
    'sha256', p_envelope_sha256,
    'parent_cosignature', jsonb_build_object(
      'parent_key_id',
        (select k.key_fingerprint from public.family_parent_keys k
          where k.family_id = 'd2000000-0000-0000-0000-000000000001'
            and k.user_id = 'd1000000-0000-0000-0000-000000000002'
            and k.scheme = 'ed25519'),
      'scheme', 'ed25519',
      'signature_b64', repeat('P', 88),
      'challenge_b64url', p_challenge_b64url)
  )
$$;

create function pg_temp.queue_prepared_case(p_case_name text)
returns void
language plpgsql
as $$
declare
  v record;
begin
  select * into v from prepared_cases where case_name = p_case_name;
  if not found then
    raise exception 'unknown prepared case %', p_case_name;
  end if;
  insert into public.commands (id, family_id, device_id, kind, payload, expires_at)
  values (
    v.command_id,
    'd2000000-0000-0000-0000-000000000001',
    'd3000000-0000-0000-0000-000000000001',
    'unenroll_device_owner',
    pg_temp.portal_payload(
      v.prepared_canonical, v.envelope_canonical, v.envelope_sha256, v.challenge_b64url),
    now() + interval '10 minutes');
end;
$$;

select extensions.is(
  (select f.split_custody_latched
     from public.families f
    where f.id = 'd2000000-0000-0000-0000-000000000001'),
  true,
  'two parent keys latch the prepared-canonical household');

select extensions.is(
  (select c.envelope_sha256 <> encode(extensions.digest(c.prepared_canonical, 'sha256'), 'hex')
     from prepared_cases c
    where c.case_name = 'exact'),
  true,
  'the portal envelope digest differs from the prepared canonical digest');

select pg_temp.queue_prepared_case('exact');
select extensions.is(
  (select count(*) from public.commands
    where id = 'd4000000-0000-0000-0000-000000000001'),
  1::bigint,
  'the exact prepared canonical is accepted despite payload.sha256 naming the envelope');

select extensions.throws_ok(
  $$select pg_temp.queue_prepared_case('wrong-command')$$,
  'PT400', 'VALIDATION_FAILED',
  'a prepared canonical for another command id is refused');

select extensions.throws_ok(
  $$select pg_temp.queue_prepared_case('wrong-device')$$,
  'PT400', 'VALIDATION_FAILED',
  'a prepared canonical for another device id is refused');

select extensions.throws_ok(
  $$select pg_temp.queue_prepared_case('wrong-kind')$$,
  'PT400', 'VALIDATION_FAILED',
  'a prepared canonical for another command kind is refused');

select extensions.throws_ok(
  $$select pg_temp.queue_prepared_case('wrong-revision')$$,
  'PT400', 'VALIDATION_FAILED',
  'a prepared canonical for another policy revision is refused');

select extensions.throws_ok(
  $$select pg_temp.queue_prepared_case('wrong-fingerprint')$$,
  'PT400', 'VALIDATION_FAILED',
  'a prepared canonical for another device fingerprint is refused');

-- ---------------------------------------------------------------------------
-- Legacy v1 remains challenge-versus-payload.sha256, with no prepared field.
-- ---------------------------------------------------------------------------
insert into public.commands (id, family_id, device_id, kind, payload, expires_at)
values (
  'd4000000-0000-0000-0000-000000000100',
  'd2000000-0000-0000-0000-000000000001',
  'd3000000-0000-0000-0000-000000000001',
  'unenroll_device_owner',
  jsonb_build_object(
    'authorization', jsonb_build_object('canonical', 'legacy-canonical'),
    'sha256', encode(extensions.digest('legacy-canonical', 'sha256'), 'hex'),
    'parent_cosignature', jsonb_build_object(
      'parent_key_id',
        (select k.key_fingerprint from public.family_parent_keys k
          where k.family_id = 'd2000000-0000-0000-0000-000000000001'
            and k.user_id = 'd1000000-0000-0000-0000-000000000002'
            and k.scheme = 'ed25519'),
      'scheme', 'ed25519',
      'signature_b64', repeat('L', 88),
      'challenge_b64url', public.pd_challenge_for('legacy-canonical'))),
  now() + interval '10 minutes');

select extensions.is(
  (select count(*) from public.commands
    where id = 'd4000000-0000-0000-0000-000000000100'),
  1::bigint,
  'the v1 authorization.canonical path still accepts its matching payload hash');

select extensions.throws_ok(
  $$insert into public.commands (id, family_id, device_id, kind, payload, expires_at)
    values (
      'd4000000-0000-0000-0000-000000000101',
      'd2000000-0000-0000-0000-000000000001',
      'd3000000-0000-0000-0000-000000000001',
      'unenroll_device_owner',
      jsonb_build_object(
        'authorization', jsonb_build_object('canonical', 'legacy-canonical'),
        'sha256', encode(extensions.digest('wrong-legacy-canonical', 'sha256'), 'hex'),
        'parent_cosignature', jsonb_build_object(
          'parent_key_id',
            (select k.key_fingerprint from public.family_parent_keys k
              where k.family_id = 'd2000000-0000-0000-0000-000000000001'
                and k.user_id = 'd1000000-0000-0000-0000-000000000002'
                and k.scheme = 'ed25519'),
          'scheme', 'ed25519',
          'signature_b64', repeat('L', 88),
          'challenge_b64url', public.pd_challenge_for('legacy-canonical'))),
      now() + interval '10 minutes')$$,
  'PT400', 'VALIDATION_FAILED',
  'the v1 path still rejects a challenge that disagrees with payload.sha256');

select * from extensions.finish();
rollback;
