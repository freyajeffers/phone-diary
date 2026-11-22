-- 09 — push dispatch: what to wake, and how failures accumulate
-- pgTAP: run with `npx supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(9);

-- ---------------------------------------------------------------------------
-- fixtures
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('33333333-3333-3333-3333-333333333333');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent'),
  ('33333333-3333-3333-3333-333333333333', 'Device user');

insert into public.families (id, name, created_by)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Family A', '11111111-1111-1111-1111-111111111111');

insert into public.family_memberships (family_id, user_id, role, status)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state) values
  ('dddddddd-dddd-dddd-dddd-dddddddddddd', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
   '33333333-3333-3333-3333-333333333333', 'Device A', 'key-a', 'fp-a', 'active');

insert into public.push_endpoints (device_id, family_id, distributor, endpoint, auth_secret)
values ('dddddddd-dddd-dddd-dddd-dddddddddddd', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        'ntfy', 'https://ntfy.sh/up_v2_topic', 'tk_secret');

-- an expired command and a live one
insert into public.commands (family_id, device_id, kind, expires_at, state) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'dddddddd-dddd-dddd-dddd-dddddddddddd',
   'pause', now() - interval '5 minutes', 'queued');

-- Assertions scope to this suite's device rather than to the whole array: a
-- developer's local database may hold other due devices, and a test must not
-- depend on being alone in the world.
select extensions.is(
  (select count(*)::int from jsonb_array_elements(public.job_push_due_v1()) e
    where e ->> 'device_id' = 'dddddddd-dddd-dddd-dddd-dddddddddddd'),
  0,
  'an endpoint whose only command has expired is not woken');

insert into public.commands (family_id, device_id, kind, expires_at, state) values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'dddddddd-dddd-dddd-dddd-dddddddddddd',
   'pause', now() + interval '1 hour', 'queued');

select extensions.is(
  (select e ->> 'endpoint' from jsonb_array_elements(public.job_push_due_v1()) e
    where e ->> 'device_id' = 'dddddddd-dddd-dddd-dddd-dddddddddddd'),
  'https://ntfy.sh/up_v2_topic',
  'a device with a live queued command is woken at its endpoint');

select extensions.is(
  (select count(*)::int from jsonb_array_elements(public.job_push_due_v1()) e
    where e ->> 'device_id' = 'dddddddd-dddd-dddd-dddd-dddddddddddd'),
  1,
  'the device appears exactly once in the due set');

-- ---------------------------------------------------------------------------
-- failure accounting
-- ---------------------------------------------------------------------------
select extensions.is(
  (public.job_push_outcome_v1('dddddddd-dddd-dddd-dddd-dddddddddddd', false, 'HTTP 500')
    ->> 'failure_count'),
  '1',
  'the first failure is counted');

select extensions.is(
  (public.job_push_outcome_v1('dddddddd-dddd-dddd-dddd-dddddddddddd', true, '')
    ->> 'failure_count'),
  '0',
  'a success resets the counter');

select public.job_push_outcome_v1('dddddddd-dddd-dddd-dddd-dddddddddddd', false, 'HTTP 500');
select public.job_push_outcome_v1('dddddddd-dddd-dddd-dddd-dddddddddddd', false, 'HTTP 500');
select public.job_push_outcome_v1('dddddddd-dddd-dddd-dddd-dddddddddddd', false, 'HTTP 500');
select public.job_push_outcome_v1('dddddddd-dddd-dddd-dddd-dddddddddddd', false, 'HTTP 500');

-- four failures above plus this one make five: the disable threshold
select extensions.is(
  (public.job_push_outcome_v1('dddddddd-dddd-dddd-dddd-dddddddddddd', false, 'HTTP 410')
    ->> 'status'),
  'disabled',
  'the fifth consecutive failure disables the endpoint');

select extensions.is(
  (select count(*)::int from jsonb_array_elements(public.job_push_due_v1()) e
    where e ->> 'device_id' = 'dddddddd-dddd-dddd-dddd-dddddddddddd'),
  0,
  'a disabled endpoint is no longer woken');

select extensions.is(
  (public.job_push_outcome_v1('00000000-0000-0000-0000-000000000000', true, '') ->> 'reason'),
  'unknown_device',
  'an outcome for an unknown device is reported, not raised');

-- ---------------------------------------------------------------------------
-- the functions are service-role only
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.job_push_due_v1()$$,
  '42501',
  null,
  'a signed-in parent cannot enumerate push targets');

select * from extensions.finish();

rollback;
