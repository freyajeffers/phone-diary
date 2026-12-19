-- 38 — a limit that fires is recorded, and reaches the parent's diary
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(5);

-- ---------------------------------------------------------------------------
-- fixtures: one family, one parent, one device
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('66666666-6666-6666-6666-666666666666'),
  ('77777777-7777-7777-7777-777777777777');

insert into public.users (id, display_name) values
  ('66666666-6666-6666-6666-666666666666', 'Parent'),
  ('77777777-7777-7777-7777-777777777777', 'Child phone');

insert into public.families (id, name, created_by) values
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', 'Limit Family', '66666666-6666-6666-6666-666666666666');
insert into public.family_memberships (family_id, user_id, role, status) values
  ('cccccccc-cccc-cccc-cccc-cccccccccccc', '66666666-6666-6666-6666-666666666666', 'owner', 'active');
insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-0000-0000-0000-0000000000c8', 'cccccccc-cccc-cccc-cccc-cccccccccccc',
        '77777777-7777-7777-7777-777777777777', 'Limit Device', 'k', 'fp-limit', 'active');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- the phone reports a block through the same path every other event takes
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"77777777-7777-7777-7777-777777777777","role":"authenticated","is_anonymous":true}';

select extensions.ok(
  public.event_type_allowed('LIMIT_REACHED'),
  'LIMIT_REACHED is part of the closed vocabulary');

with batch as (
  select jsonb_build_array(
    jsonb_build_object(
      'event_id', '00000000-0000-0000-0000-00000000c8a1',
      'event_type', 'LIMIT_REACHED',
      'observed_at', to_char(now() - interval '2 minutes', 'YYYY-MM-DD"T"HH24:MI:SSOF'),
      'payload', jsonb_build_object(
        'package', 'org.lineageos.jelly',
        'label', 'Browser',
        'budget_seconds', 60,
        'used_seconds', 110,
        'paused', false))) as body
)
select extensions.is(
  (public.rpc_ingest_events_v1(body)) ->> 'accepted',
  '1',
  'the phone can report that a limit blocked an app')
from batch;

select extensions.throws_ok(
  $$select public.rpc_ingest_events_v1(jsonb_build_array(
      jsonb_build_object(
        'event_id', '00000000-0000-0000-0000-0000000bad01',
        'event_type', 'MADE_UP_EVENT',
        'observed_at', to_char(now(), 'YYYY-MM-DD"T"HH24:MI:SSOF'),
        'payload', jsonb_build_object())))$$,
  'PT422', 'VALIDATION_FAILED',
  'a type nothing can render is refused at the boundary, not stored');

-- ---------------------------------------------------------------------------
-- and the parent sees it, with the app's name rather than its package
-- ---------------------------------------------------------------------------
set local request.jwt.claims = '{"sub":"66666666-6666-6666-6666-666666666666","role":"authenticated"}';

select extensions.is(
  (select count(*)::int from jsonb_array_elements(
     public.rpc_activity_v1('dddddddd-0000-0000-0000-0000000000c8', 50)) e
   where e->>'event_type' = 'LIMIT_REACHED'),
  1,
  'the timeline includes the block');

select extensions.is(
  (select e->>'label' from jsonb_array_elements(
     public.rpc_activity_v1('dddddddd-0000-0000-0000-0000000000c8', 50)) e
   where e->>'event_type' = 'LIMIT_REACHED' limit 1),
  'Browser',
  'the row carries the app name the parent recognises');

select * from extensions.finish();
rollback;
