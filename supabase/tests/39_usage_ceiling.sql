-- 39 — usage is capped at what the day has contained
-- pgTAP: run with `supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(6);

-- ---------------------------------------------------------------------------
-- fixtures: a parent, a family, and a phone enrolled long enough that the window
-- is "today" rather than "since pairing"
-- ---------------------------------------------------------------------------
insert into auth.users (id) values ('99999999-9999-9999-9999-999999999999');
insert into public.users (id, display_name) values ('99999999-9999-9999-9999-999999999999', 'Parent');

insert into public.families (id, name, created_by, timezone)
values ('cccccccc-cccc-cccc-cccc-cccccccccccc', 'Ceiling Family',
        '99999999-9999-9999-9999-999999999999', 'UTC');

insert into public.family_memberships (family_id, user_id, role, status)
values ('cccccccc-cccc-cccc-cccc-cccccccccccc', '99999999-9999-9999-9999-999999999999',
        'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, platform, public_key_pem,
                            key_fingerprint, enrollment_state, created_at, timezone)
values ('dddddddd-0000-0000-0000-000000000039', 'cccccccc-cccc-cccc-cccc-cccccccccccc',
        '99999999-9999-9999-9999-999999999999', 'Overlap phone', 'android', 'k', 'fp-39',
        'active', now() - interval '30 days', 'UTC');

-- Five packages reporting overlapping foreground time, as Waydroid's statistics do:
-- together they claim 25 hours inside one day.
insert into public.usage_buckets (family_id, device_id, local_date, timezone, package_name,
                                  category, foreground_seconds, source, completeness)
select 'cccccccc-cccc-cccc-cccc-cccccccccccc', 'dddddddd-0000-0000-0000-000000000039',
       (now() at time zone 'UTC')::date, 'UTC', pkg, 'other', 18000, 'usage_stats', 'partial'
from unnest(array['com.a', 'com.b', 'com.c', 'com.d', 'com.e']) as pkg;

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

set local role authenticated;
set local request.jwt.claims = '{"sub":"99999999-9999-9999-9999-999999999999","role":"authenticated"}';

-- ---------------------------------------------------------------------------
-- the impossible total is refused, and the fact is reported
-- ---------------------------------------------------------------------------
select extensions.is(
  (public.rpc_device_usage_v1('dddddddd-0000-0000-0000-000000000039')) ->> 'clamped',
  'true',
  'a total above the elapsed day is reported as clamped');

select extensions.is(
  (public.rpc_device_usage_v1('dddddddd-0000-0000-0000-000000000039')) ->> 'seconds',
  (public.rpc_device_usage_v1('dddddddd-0000-0000-0000-000000000039')) ->> 'ceiling_seconds',
  'the number shown is the ceiling, not the overlapping sum');

select extensions.ok(
  ((public.rpc_device_usage_v1('dddddddd-0000-0000-0000-000000000039')) ->> 'seconds')::bigint
    <= 86400,
  'and it can never exceed a day');

-- ---------------------------------------------------------------------------
-- a plausible total passes through untouched
-- ---------------------------------------------------------------------------
-- usage_buckets is append-only evidence (R7-01): a bucket is never deleted or
-- rewritten to set a test up, and 20261220020100 made that an ENABLE ALWAYS
-- trigger. The impossible total above is left in place and this half uses a
-- second phone.
reset role;
-- A second phone needs a second device account: a user has one device row.
insert into auth.users (id) values ('99999999-9999-9999-9999-999999999998');
insert into public.users (id, display_name)
values ('99999999-9999-9999-9999-999999999998', 'Second phone user');
insert into public.devices (id, family_id, user_id, nickname, platform, public_key_pem,
                            key_fingerprint, enrollment_state, created_at, timezone)
values ('dddddddd-0000-0000-0000-00000000003a', 'cccccccc-cccc-cccc-cccc-cccccccccccc',
        '99999999-9999-9999-9999-999999999998', 'Plausible phone', 'android', 'k', 'fp-39b',
        'active', now() - interval '30 days', 'UTC');
-- Half of the day so far, not a constant. A fixed 600 s is above the ceiling in the
-- first ten minutes after midnight — the day has not contained 600 s yet — so this file
-- failed once a day, at exactly the moment nobody is watching.
insert into public.usage_buckets (family_id, device_id, local_date, timezone, package_name,
                                  category, foreground_seconds, source, completeness)
select 'cccccccc-cccc-cccc-cccc-cccccccccccc', 'dddddddd-0000-0000-0000-00000000003a',
       (now() at time zone 'UTC')::date, 'UTC', 'com.a', 'other',
       greatest(1, extract(epoch from (now() - date_trunc('day', now())))::int / 2),
       'usage_stats', 'partial';
reset role;

set local role authenticated;
set local request.jwt.claims = '{"sub":"99999999-9999-9999-9999-999999999999","role":"authenticated"}';

select extensions.is(
  (public.rpc_device_usage_v1('dddddddd-0000-0000-0000-00000000003a')) ->> 'seconds',
  (select foreground_seconds::text from public.usage_buckets
    where device_id = 'dddddddd-0000-0000-0000-00000000003a'),
  'an ordinary total is shown as reported');

select extensions.is(
  (public.rpc_device_usage_v1('dddddddd-0000-0000-0000-00000000003a')) ->> 'clamped',
  'false',
  'and is not marked clamped');

-- A stranger cannot read it, and is told "not found" rather than "forbidden": a 403
-- would confirm that this device id exists, which is itself information.
set local request.jwt.claims = '{"sub":"99999999-9999-9999-9998-999999999999","role":"authenticated"}';
select extensions.throws_ok(
  $$select public.rpc_device_usage_v1('dddddddd-0000-0000-0000-000000000039')$$,
  'PT404', 'NOT_FOUND',
  'a stranger gets not-found, not a confirmation that the device exists');

select * from extensions.finish();
rollback;