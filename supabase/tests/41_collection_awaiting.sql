-- 41 — "everything required is being collected" must be a claim about delivery
--
-- The portal asserted it from consent flags alone. A phone that had agreed to screen
-- capture and never sent a screen event was described as fully collected, with an empty
-- timeline — indistinguishable, to a parent, from a quiet evening.
begin;

create extension if not exists pgtap with schema extensions;

-- Four categories, all requiring something different to count as evidence.
select extensions.plan(5);

insert into auth.users (id) values ('66666666-6666-6666-6666-666666666666');
insert into public.users (id, display_name) values ('66666666-6666-6666-6666-666666666666', 'Parent');

insert into public.families (id, name, created_by) values
  ('dddddddd-dddd-dddd-dddd-dddddddddddd', 'Gap House', '66666666-6666-6666-6666-666666666666');
insert into public.family_memberships (family_id, user_id, role, status) values
  ('dddddddd-dddd-dddd-dddd-dddddddddddd', '66666666-6666-6666-6666-666666666666', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('eeeeeeee-0000-0000-0000-000000000041', 'dddddddd-dddd-dddd-dddd-dddddddddddd',
        '66666666-6666-6666-6666-666666666666', 'Quiet phone', 'k', 'fp-gap', 'active');

-- Consented to everything the policy asks for. Consent is not evidence.
insert into public.permission_consents (family_id, device_id, category, disclosure_version, enabled, source, granted_at)
values
  ('dddddddd-dddd-dddd-dddd-dddddddddddd', 'eeeeeeee-0000-0000-0000-000000000041', 'screen', 1, true, 'settings', now()),
  ('dddddddd-dddd-dddd-dddd-dddddddddddd', 'eeeeeeee-0000-0000-0000-000000000041', 'usage', 1, true, 'settings', now());
insert into public.device_capabilities (device_id, capability, state, checked_at)
values
  ('eeeeeeee-0000-0000-0000-000000000041', 'accessibility', 'granted', now()),
  ('eeeeeeee-0000-0000-0000-000000000041', 'usage_access', 'granted', now());

-- A revision hangs off a policy row, and the policy is per device: that is why a newly
-- paired phone starts with no policy even when the family published for another one.
insert into public.policies (family_id, device_id, current_revision, status, created_by)
values ('dddddddd-dddd-dddd-dddd-dddddddddddd', 'eeeeeeee-0000-0000-0000-000000000041', 1,
        'published', '66666666-6666-6666-6666-666666666666');

-- The revision row is written directly: publishing goes through the signing function,
-- which is an Edge Function and not reachable from pgTAP. The signature is not what
-- this test is about — device_collection_gaps reads the body.
-- Exactly one signing key may be active, and a development database usually has one
-- already (the seed installs it). Reuse it; only stand one up when the database is bare.
insert into public.signing_keys (key_id, algorithm, public_key_pem, status)
select 'gap-test-key', 'Ed25519', 'test-public-key', 'active'
 where not exists (select 1 from public.signing_keys where status = 'active');

insert into public.policy_revisions
  (policy_id, family_id, device_id, revision, body, envelope, body_sha256,
   signature, signing_key_id, effective_from, published_by, published_at)
select p.id, p.family_id, p.device_id, 1,
       '{"rules":{"collection":{"required":["screen","usage"]},"apps":[]}}'::jsonb,
       '{}'::jsonb,
       repeat('a', 64), 'test-signature',
       (select key_id from public.signing_keys where status = 'active' limit 1), now(),
       '66666666-6666-6666-6666-666666666666', now()
  from public.policies p
 where p.device_id = 'eeeeeeee-0000-0000-0000-000000000041';

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"66666666-6666-6666-6666-666666666666","role":"authenticated"}';

-- ---------------------------------------------------------------------------
-- consented, required, and silent
-- ---------------------------------------------------------------------------
select extensions.is(
  (public.device_collection_gaps('eeeeeeee-0000-0000-0000-000000000041') -> 'unsatisfied'),
  '[]'::jsonb,
  'nothing is missing consent — this is not the consent case');

select extensions.is(
  (public.device_collection_gaps('eeeeeeee-0000-0000-0000-000000000041') -> 'awaiting'),
  '["screen", "usage"]'::jsonb,
  'both required categories are reported as waited-for, not as collected');

-- ---------------------------------------------------------------------------
-- an old event does not count: the window is about the last day, not all time
-- ---------------------------------------------------------------------------
reset role;
insert into public.device_events
  (family_id, device_id, event_id, event_type, observed_at, recorded_at, retention_expires_at)
values ('dddddddd-dddd-dddd-dddd-dddddddddddd', 'eeeeeeee-0000-0000-0000-000000000041',
        '00000000-0000-0000-0000-0000000000a2', 'SCREEN_ON', now() - interval '30 hours',
        now() - interval '30 hours', now() + interval '30 days');

set local role authenticated;
set local request.jwt.claims = '{"sub":"66666666-6666-6666-6666-666666666666","role":"authenticated"}';

select extensions.is(
  (public.device_collection_gaps('eeeeeeee-0000-0000-0000-000000000041') -> 'awaiting'),
  '["screen", "usage"]'::jsonb,
  'a screen event from yesterday no longer proves today is being collected');

-- ---------------------------------------------------------------------------
-- one arrives now, the other still does not
-- ---------------------------------------------------------------------------
reset role;
insert into public.device_events
  (family_id, device_id, event_id, event_type, observed_at, recorded_at, retention_expires_at)
values ('dddddddd-dddd-dddd-dddd-dddddddddddd', 'eeeeeeee-0000-0000-0000-000000000041',
        '00000000-0000-0000-0000-0000000000a1', 'SCREEN_ON', now(), now(),
        now() + interval '30 days');

set local role authenticated;
set local request.jwt.claims = '{"sub":"66666666-6666-6666-6666-666666666666","role":"authenticated"}';

select extensions.is(
  (public.device_collection_gaps('eeeeeeee-0000-0000-0000-000000000041') -> 'awaiting'),
  '["usage"]'::jsonb,
  'a fresh screen event satisfies screen, and only screen');

-- ---------------------------------------------------------------------------
-- usage evidence lives in a different table, and counts
-- ---------------------------------------------------------------------------
reset role;
insert into public.usage_buckets (family_id, device_id, local_date, package_name, foreground_seconds)
values ('dddddddd-dddd-dddd-dddd-dddddddddddd', 'eeeeeeee-0000-0000-0000-000000000041',
        current_date, 'com.example.app', 600);

set local role authenticated;
set local request.jwt.claims = '{"sub":"66666666-6666-6666-6666-666666666666","role":"authenticated"}';

select extensions.is(
  (public.device_collection_gaps('eeeeeeee-0000-0000-0000-000000000041') -> 'awaiting'),
  '[]'::jsonb,
  'a usage bucket satisfies usage, and nothing is left waiting');

select * from extensions.finish();
rollback;
