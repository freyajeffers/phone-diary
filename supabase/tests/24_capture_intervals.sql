-- 24 — capture intervals belong to the policy
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(8);

insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('33333333-3333-3333-3333-333333333333');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Parent'),
  ('33333333-3333-3333-3333-333333333333', 'Device user');

insert into public.families (id, name, created_by)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Interval Family', '11111111-1111-1111-1111-111111111111');

insert into public.family_memberships (family_id, user_id, role, status)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-0000-0000-0000-0000000000e1', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Interval Device', 'k', 'fp-int', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- Defaults
-- ---------------------------------------------------------------------------
select extensions.is(
  public.policy_capture_v1('{"rules":{}}'::jsonb) ->> 'screen_text_seconds',
  '10',
  'screen text is captured every 10 seconds unless the policy says otherwise');

select extensions.is(
  public.policy_capture_v1('{"rules":{}}'::jsonb) ->> 'app_open_seconds',
  '10',
  'app opens default to 10 seconds, not 10 minutes');

select extensions.is(
  public.policy_capture_v1('{"rules":{"capture":{"sync_minutes":60}}}'::jsonb) ->> 'sync_minutes',
  '60',
  'a stated interval is used as given');

-- ---------------------------------------------------------------------------
-- Clamps
-- ---------------------------------------------------------------------------
select extensions.is(
  public.policy_capture_v1('{"rules":{"capture":{"screen_text_seconds":1}}}'::jsonb) ->> 'screen_text_seconds',
  '5',
  'below the floor is clamped up, so a device cannot be told to poll continuously');

select extensions.is(
  public.policy_capture_v1('{"rules":{"capture":{"screen_text_seconds":99999}}}'::jsonb) ->> 'screen_text_seconds',
  '600',
  'above the ceiling is clamped down, so a policy cannot mute the feature by accident');

-- ---------------------------------------------------------------------------
-- Validation
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.is(
  (public.rpc_validate_policy_v1(
     'dddddddd-0000-0000-0000-0000000000e1',
     '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}],"capture":{"screen_text_seconds":30}}}'::jsonb
   )) ->> 'valid',
  'true',
  'a policy with a sensible interval validates');

select extensions.is(
  (public.rpc_validate_policy_v1(
     'dddddddd-0000-0000-0000-0000000000e1',
     '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}],"capture":{"screen_text_seconds":2}}}'::jsonb
   )) ->> 'valid',
  'false',
  'an interval outside the range is refused rather than silently clamped');

select extensions.is(
  (public.rpc_validate_policy_v1(
     'dddddddd-0000-0000-0000-0000000000e1',
     '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}],"capture":{"screen_text_seconds":"often"}}}'::jsonb
   )) ->> 'valid',
  'false',
  'a non-numeric interval is a validation error');

select * from extensions.finish();

rollback;
