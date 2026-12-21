-- 62 — child profiles and cross-device shared budgets
-- pgTAP: run with `supabase test db`
--
-- One child, two screens. The property the card asks for is arithmetic that no page can
-- paper over: a 60-minute limit is 60 minutes across the phone and the tablet, so the
-- figure the household sees is the binding budget (the strictest one any device declared)
-- against the sum of what every device reported. The assertions below pin the arithmetic,
-- the idempotence of a retried upload, the per-day isolation, and the two honest things
-- the figure says when it cannot be enforced: `split_brain` and `overshoot_seconds`.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.no_plan();

-- ---------------------------------------------------------------------------
-- Fixtures
-- ---------------------------------------------------------------------------
insert into auth.users (id, email) values
  ('b1000000-0000-0000-0000-000000000001', 'house-owner@example.test'),
  ('b1000000-0000-0000-0000-000000000002', 'house-viewer@example.test'),
  ('b1000000-0000-0000-0000-000000000003', 'house-outsider@example.test'),
  ('b1000000-0000-0000-0000-000000000004', 'phone-a@example.test'),
  ('b1000000-0000-0000-0000-000000000005', 'phone-b@example.test');

insert into public.users (id, display_name) values
  ('b1000000-0000-0000-0000-000000000001', 'House Owner'),
  ('b1000000-0000-0000-0000-000000000002', 'House Viewer'),
  ('b1000000-0000-0000-0000-000000000003', 'House Outsider'),
  ('b1000000-0000-0000-0000-000000000004', 'Phone A'),
  ('b1000000-0000-0000-0000-000000000005', 'Phone B');

insert into public.families (id, name, created_by) values
  ('b2000000-0000-0000-0000-000000000001', 'Budget household',
   'b1000000-0000-0000-0000-000000000001'),
  ('b2000000-0000-0000-0000-000000000002', 'Other household',
   'b1000000-0000-0000-0000-000000000003');

insert into public.family_memberships (family_id, user_id, role, status) values
  ('b2000000-0000-0000-0000-000000000001', 'b1000000-0000-0000-0000-000000000001', 'owner', 'active'),
  ('b2000000-0000-0000-0000-000000000001', 'b1000000-0000-0000-0000-000000000002', 'viewer', 'active'),
  ('b2000000-0000-0000-0000-000000000002', 'b1000000-0000-0000-0000-000000000003', 'owner', 'active');

-- Two devices enrolled before anything is assigned: each gets a profile of its own.
insert into public.devices
  (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state, timezone,
   last_seen_at)
values
  ('b3000000-0000-0000-0000-000000000001', 'b2000000-0000-0000-0000-000000000001',
   'b1000000-0000-0000-0000-000000000004', 'Her phone', 'key-a', 'fp-b-a', 'active',
   'America/Los_Angeles', now()),
  ('b3000000-0000-0000-0000-000000000002', 'b2000000-0000-0000-0000-000000000001',
   'b1000000-0000-0000-0000-000000000005', 'Her tablet', 'key-b', 'fp-b-b', 'active',
   'America/Los_Angeles', now()),
  ('b3000000-0000-0000-0000-000000000003', 'b2000000-0000-0000-0000-000000000002',
   'b1000000-0000-0000-0000-000000000003', 'Other phone', 'key-c', 'fp-b-c', 'active',
   'America/Los_Angeles', now());

-- ---------------------------------------------------------------------------
-- Every device has a person to belong to, without a page having to say so
-- ---------------------------------------------------------------------------
select extensions.ok(
  (select child_profile_id is not null from public.devices
    where id = 'b3000000-0000-0000-0000-000000000001'),
  'a device enrolled now is given a child profile by the trigger');

select extensions.is(
  (select p.name from public.child_profiles p
     join public.devices d on d.child_profile_id = p.id
    where d.id = 'b3000000-0000-0000-0000-000000000001'),
  'Her phone',
  'the profile starts named after the phone, so the household page is not blank');

select extensions.is(
  (select count(*)::int from public.devices where child_profile_id is null),
  0,
  'no device is left outside every budget');

-- ---------------------------------------------------------------------------
-- Two screens, one budget
-- ---------------------------------------------------------------------------
insert into public.policies (family_id, device_id, current_revision, status, created_by) values
  ('b2000000-0000-0000-0000-000000000001', 'b3000000-0000-0000-0000-000000000001',
   1, 'published', 'b1000000-0000-0000-0000-000000000001'),
  ('b2000000-0000-0000-0000-000000000001', 'b3000000-0000-0000-0000-000000000002',
   1, 'published', 'b1000000-0000-0000-0000-000000000001');

update public.signing_keys set status = 'retired' where status = 'active';
insert into public.signing_keys (key_id, algorithm, public_key_pem, status)
values ('budget-test-key', 'Ed25519', 'test-public-key', 'active');

insert into public.policy_revisions
  (policy_id, family_id, device_id, revision, body, envelope, body_sha256,
   signature, signing_key_id, effective_from, published_by, published_at)
select p.id, p.family_id, p.device_id, 1,
       case p.device_id
         when 'b3000000-0000-0000-0000-000000000001'::uuid then
           '{"rules":{"apps":[{"package":"com.example.chat","daily_budget_seconds":3600},
                              {"package":"com.example.game","daily_budget_seconds":1800}]}}'::jsonb
         else
           '{"rules":{"apps":[{"package":"com.example.chat","daily_budget_seconds":1800}]}}'::jsonb
       end,
       '{}'::jsonb, repeat('d', 64), 'test-signature', 'budget-test-key', now(),
       'b1000000-0000-0000-0000-000000000001', now()
from public.policies p
where p.family_id = 'b2000000-0000-0000-0000-000000000001';

-- The product keys a day by the *profile's* timezone, not the session's
-- (`(now() at time zone profile.timezone)::date`). This file used `(select d from budget_day)`, which
-- agreed with that all day and disagreed for the eight hours after UTC midnight while
-- Pacific was still on the previous day — five assertions failed in that window and passed
-- in the rest. One fixture day, taken from the same expression the reader uses.
create temporary table budget_day on commit drop as
  select (now() at time zone p.timezone)::date as d
  from public.child_profiles p
  where p.id = (select child_profile_id from public.devices
                 where id = 'b3000000-0000-0000-0000-000000000001');

insert into public.usage_buckets
  (family_id, device_id, local_date, package_name, foreground_seconds)
values
  ('b2000000-0000-0000-0000-000000000001', 'b3000000-0000-0000-0000-000000000001',
   (select d from budget_day), 'com.example.chat', 1200),
  ('b2000000-0000-0000-0000-000000000001', 'b3000000-0000-0000-0000-000000000001',
   (select d from budget_day), 'com.example.game', 600),
  ('b2000000-0000-0000-0000-000000000001', 'b3000000-0000-0000-0000-000000000002',
   (select d from budget_day), 'com.example.chat', 900);

-- The tablet is the same child as the phone.
set local role authenticated;
set local request.jwt.claims = '{"sub":"b1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  (public.rpc_assign_device_profile_v1(
     'b3000000-0000-0000-0000-000000000002',
     (select child_profile_id from public.devices
       where id = 'b3000000-0000-0000-0000-000000000001')) ->> 'changed')::boolean,
  true,
  'a parent can file a second screen under the same child');
reset role;

select extensions.is(
  (select count(*)::int from public.devices
    where family_id = 'b2000000-0000-0000-0000-000000000001'
      and child_profile_id = (select child_profile_id from public.devices
                               where id = 'b3000000-0000-0000-0000-000000000001')),
  2,
  'both devices now report into one profile');

-- ---------------------------------------------------------------------------
-- The arithmetic a parent sees
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"b1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.is(
  (public.rpc_child_profile_budget_v1(
     (select child_profile_id from public.devices
       where id = 'b3000000-0000-0000-0000-000000000001')) ->> 'budget_seconds')::int,
  3600,
  'the household budget is the sum of the binding limits: chat 30 min + game 30 min');

select extensions.is(
  (public.rpc_child_profile_budget_v1(
     (select child_profile_id from public.devices
       where id = 'b3000000-0000-0000-0000-000000000001')) ->> 'used_seconds')::int,
  2700,
   'usage is summed across the screens: 20 + 10 chat minutes and 10 game minutes');

select extensions.is(
  (public.rpc_child_profile_budget_v1(
     (select child_profile_id from public.devices
       where id = 'b3000000-0000-0000-0000-000000000001')) ->> 'overshoot_seconds')::int,
  300,
  'the ten minutes the tablet spent past the shared chat limit is reported as overshoot');

select extensions.is(
  (select (a ->> 'budget_seconds')::int
     from jsonb_array_elements(
            public.rpc_child_profile_budget_v1(
              (select child_profile_id from public.devices
                where id = 'b3000000-0000-0000-0000-000000000001')) -> 'apps') a
    where a ->> 'package' = 'com.example.chat'),
  1800,
  'the strictest declared budget binds: 30 minutes on the phone became 30 for the child');

select extensions.is(
  (public.rpc_child_profile_budget_v1(
     (select child_profile_id from public.devices
       where id = 'b3000000-0000-0000-0000-000000000001')) ->> 'split_brain')::boolean,
  false,
  'both screens checked in recently, so there is no split brain to report');
reset role;

-- ---------------------------------------------------------------------------
-- A retried upload changes nothing, and a changed one moves the sequence once
-- ---------------------------------------------------------------------------
select extensions.is(
  public.recompute_shared_budget(
    (select child_profile_id from public.devices
      where id = 'b3000000-0000-0000-0000-000000000001'), (select d from budget_day)),
  (select budget_seq from public.child_profiles
    where id = (select child_profile_id from public.devices
                 where id = 'b3000000-0000-0000-0000-000000000001')),
  'recomputing an unchanged day does not bump the invalidation sequence');

-- A retried upload changes nothing. usage_buckets is append-only evidence
-- (20261220020100 makes even an owner UPDATE raise APPEND_ONLY), so a retry is
-- expressed as what it is on the wire: the same bucket reported again is
-- refused by the unique key and the snapshot does not move.
insert into public.usage_buckets
  (family_id, device_id, local_date, package_name, foreground_seconds)
values
  ('b2000000-0000-0000-0000-000000000001', 'b3000000-0000-0000-0000-000000000001',
   (select d from budget_day), 'com.example.chat', 1200)
on conflict do nothing;

select extensions.is(
  (select used_seconds from public.shared_budget_snapshots
    where local_date = (select d from budget_day)
      and child_profile_id = (select child_profile_id from public.devices
                               where id = 'b3000000-0000-0000-0000-000000000001')),
  2700,
  'a retried batch leaves the shared total where it was');

-- A real change is a new observation, not a rewrite of the old one.
insert into public.usage_buckets
  (family_id, device_id, local_date, package_name, foreground_seconds, source)
values
  ('b2000000-0000-0000-0000-000000000001', 'b3000000-0000-0000-0000-000000000001',
   (select d from budget_day), 'com.example.chat', 100, 'device_report');

select extensions.is(
  (select used_seconds from public.shared_budget_snapshots
    where local_date = (select d from budget_day)
      and child_profile_id = (select child_profile_id from public.devices
                               where id = 'b3000000-0000-0000-0000-000000000001')),
  2800,
  'a real change is reflected in the snapshot');

select extensions.is(
  (select overshoot_seconds from public.shared_budget_snapshots
    where local_date = (select d from budget_day)
      and child_profile_id = (select child_profile_id from public.devices
                               where id = 'b3000000-0000-0000-0000-000000000001')),
  400,
  'the overshoot follows the same change');

-- ---------------------------------------------------------------------------
-- Yesterday is its own day
-- ---------------------------------------------------------------------------
insert into public.usage_buckets
  (family_id, device_id, local_date, package_name, foreground_seconds)
values
  ('b2000000-0000-0000-0000-000000000001', 'b3000000-0000-0000-0000-000000000001',
   (select d from budget_day) - 1, 'com.example.chat', 300);

select extensions.is(
  (select used_seconds from public.shared_budget_snapshots
    where local_date = (select d from budget_day)
      and child_profile_id = (select child_profile_id from public.devices
                               where id = 'b3000000-0000-0000-0000-000000000001')),
  2800,
  'a bucket for yesterday does not change today');

select extensions.is(
  (select public.recompute_shared_budget(
     (select child_profile_id from public.devices
       where id = 'b3000000-0000-0000-0000-000000000001'), (select d from budget_day) - 1)),
  (select seq from public.shared_budget_snapshots
     where local_date = (select d from budget_day) - 1
       and child_profile_id = (select child_profile_id from public.devices
                                where id = 'b3000000-0000-0000-0000-000000000001')),
  'yesterday has its own snapshot and its own sequence');

select extensions.is(
  (select used_seconds from public.shared_budget_snapshots
    where local_date = (select d from budget_day) - 1
      and child_profile_id = (select child_profile_id from public.devices
                               where id = 'b3000000-0000-0000-0000-000000000001')),
  300,
  'yesterday totals only what yesterday contained');

-- ---------------------------------------------------------------------------
-- Split brain is reported, not hidden
-- ---------------------------------------------------------------------------
update public.devices
   set last_seen_at = now() - interval '1 hour'
 where id = 'b3000000-0000-0000-0000-000000000002';

set local role authenticated;
set local request.jwt.claims = '{"sub":"b1000000-0000-0000-0000-000000000002","role":"authenticated"}';
select extensions.is(
  (public.rpc_child_profile_budget_v1(
     (select child_profile_id from public.devices
       where id = 'b3000000-0000-0000-0000-000000000001')) ->> 'split_brain')::boolean,
  true,
  'a viewer is told the household figure may be under-counted: one screen is silent');
reset role;

select extensions.ok(
  (select (d ->> 'stale')::boolean
     from jsonb_array_elements(
            public.pd_profile_budget_json(
              (select p from public.child_profiles p
                where p.id = (select child_profile_id from public.devices
                               where id = 'b3000000-0000-0000-0000-000000000001'))) -> 'devices') d
    where d ->> 'id' = 'b3000000-0000-0000-0000-000000000002'),
  'the silent screen is named in the figure rather than averaged away');

-- ---------------------------------------------------------------------------
-- Who may read it
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"b1000000-0000-0000-0000-000000000003","role":"authenticated"}';
select extensions.throws_ok(
  $$select public.rpc_child_profile_budget_v1(
      (select child_profile_id from public.devices
        where id = 'b3000000-0000-0000-0000-000000000001'))$$,
  'PT404', 'NOT_FOUND',
  'an outsider cannot read another household child, and is not told it exists');
reset role;

set local role authenticated;
set local request.jwt.claims = '{"sub":"b1000000-0000-0000-0000-000000000002","role":"authenticated"}';
select extensions.is(
  (select count(*)::int from public.child_profiles
    where family_id = 'b2000000-0000-0000-0000-000000000001'),
  2,
  'a viewer can list the children she may see a limit summary for');
reset role;

-- ---------------------------------------------------------------------------
-- The phone reads its own household figure
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"b1000000-0000-0000-0000-000000000004","role":"authenticated"}';
select extensions.is(
  (public.rpc_device_shared_budget_v1() ->> 'used_seconds')::int,
  2800,
  'a reconnecting phone can compare its own count with what the household spent');
reset role;

-- ---------------------------------------------------------------------------
-- Assigning a screen
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"b1000000-0000-0000-0000-000000000001","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.rpc_assign_device_profile_v1(
      'b3000000-0000-0000-0000-000000000003',
      (select child_profile_id from public.devices
        where id = 'b3000000-0000-0000-0000-000000000001'))$$,
  'PT404', 'NOT_FOUND',
  'a phone from another household cannot be filed under this child');

select extensions.throws_ok(
  $$select public.rpc_create_child_profile_v1(
      'b2000000-0000-0000-0000-000000000001', '   ')$$,
  'PT400', 'VALIDATION_FAILED',
  'a child needs a name');

select extensions.throws_ok(
  $$select public.rpc_create_child_profile_v1(
      'b2000000-0000-0000-0000-000000000001', 'Robin', 'Mars/Olympus')$$,
  'PT400', 'VALIDATION_FAILED',
  'a child needs a timezone Postgres knows, because every "today" is measured in it');

select extensions.throws_ok(
  $$select public.rpc_create_child_profile_v1(
      'b2000000-0000-0000-0000-000000000001', 'Robin', null, 901)$$,
  'PT400', 'VALIDATION_FAILED',
  'the offline grace is bounded at the plan''s 900 seconds');

select extensions.is(
  (public.rpc_create_child_profile_v1(
     'b2000000-0000-0000-0000-000000000001', 'Robin', 'America/New_York', 900)
   ->> 'offline_grace_margin_seconds')::int,
  900,
  'a second child can be created with her own timezone and grace');
reset role;

select extensions.ok(
  exists (select 1 from public.audit_log
           where family_id = 'b2000000-0000-0000-0000-000000000001'
             and action = 'CHILD_PROFILE_CREATED'),
  'creating a child is written into the household audit chain');

-- ---------------------------------------------------------------------------
-- A phone with no profile is not a crash
-- ---------------------------------------------------------------------------
select extensions.is(
  (select count(*)::int from public.devices where child_profile_id is null),
  0,
  'the backfill left nothing behind');

select extensions.is(
  (select count(*)::int from public.shared_budget_snapshots
    where child_profile_id = (select child_profile_id from public.devices
                               where id = 'b3000000-0000-0000-0000-000000000001')),
  2,
  'one snapshot per child and day: today and yesterday for the phone-and-tablet child');

select extensions.is(
  (select s.used_seconds
     from public.shared_budget_snapshots s
    where s.child_profile_id = (select id from public.child_profiles
                                 where name = 'Her tablet'
                                   and family_id = 'b2000000-0000-0000-0000-000000000001')
      and s.local_date = (select d from budget_day)),
  0,
  'the profile the tablet left no longer claims the time it spent there');

select * from extensions.finish();
rollback;
