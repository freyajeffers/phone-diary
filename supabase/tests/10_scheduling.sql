-- 10 — scheduling: retention windows, push flush contract, cron registration
-- pgTAP: run with `npx supabase test db`
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(11);

-- ---------------------------------------------------------------------------
-- fixtures
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('11111111-1111-1111-1111-111111111111'),
  ('33333333-3333-3333-3333-333333333333');

insert into public.users (id, display_name) values
  ('11111111-1111-1111-1111-111111111111', 'Owner'),
  ('33333333-3333-3333-3333-333333333333', 'Device user');

insert into public.families (id, name, created_by)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Retention Family', '11111111-1111-1111-1111-111111111111');

insert into public.family_memberships (family_id, user_id, role, status)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', '11111111-1111-1111-1111-111111111111', 'owner', 'active');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('dddddddd-0000-0000-0000-000000000001', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        '33333333-3333-3333-3333-333333333333', 'Retention Device', 'k', 'fp-ret', 'active');

-- one event past its window, one still inside it
insert into public.device_events (
  family_id, device_id, event_id, event_type, observed_at, recorded_at, retention_expires_at)
values
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'dddddddd-0000-0000-0000-000000000001',
   '00000000-0000-0000-0000-000000000001', 'APP_FOREGROUND_STARTED',
   now() - interval '80 hours', now() - interval '80 hours', now() - interval '8 hours'),
  ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'dddddddd-0000-0000-0000-000000000001',
   '00000000-0000-0000-0000-000000000002', 'APP_FOREGROUND_STARTED',
   now() - interval '1 hour', now() - interval '1 hour', now() + interval '71 hours');

-- expired and live pairing codes
insert into public.enrollment_sessions (family_id, code_hash, created_by, expires_at)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', extensions.digest('OLDC0DE1', 'sha256'),
        '11111111-1111-1111-1111-111111111111', now() - interval '3 days');

insert into public.enrollment_sessions (family_id, code_hash, created_by, expires_at)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', extensions.digest('NEWC0DE2', 'sha256'),
        '11111111-1111-1111-1111-111111111111', now() + interval '10 minutes');

-- a terminal command well outside the window, and a queued one that must survive
insert into public.commands (family_id, device_id, kind, expires_at, state, applied_at)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'dddddddd-0000-0000-0000-000000000001',
        'pause', now() - interval '20 days', 'applied', now() - interval '20 days');

insert into public.commands (family_id, device_id, kind, expires_at, state)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'dddddddd-0000-0000-0000-000000000001',
        'pause', now() + interval '1 hour', 'queued');

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- retention
-- ---------------------------------------------------------------------------
select extensions.is(
  (public.job_retention_v1() ->> 'device_events_offloaded')::int >= 1,
  true,
  'retention offloads the event past its window rather than destroying it');

select extensions.is(
  (select count(*)::int from public.archived_device_events
    where device_id = 'dddddddd-0000-0000-0000-000000000001'),
  1,
  'the expired event is in the archive, still readable');

select extensions.is(
  (select count(*)::int from public.device_events
    where device_id = 'dddddddd-0000-0000-0000-000000000001'
      and retention_expires_at > now()),
  1,
  'the event still inside its window survives');

select extensions.is(
  (select count(*)::int from public.enrollment_sessions
    where family_id = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa'),
  1,
  'the expired pairing code is removed and the live one kept');

select extensions.is(
  (select count(*)::int from public.commands
    where family_id = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa'
      and state = 'applied'),
  0,
  'a terminal command older than the window is removed');

select extensions.is(
  (select count(*)::int from public.commands
    where family_id = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa'
      and state = 'queued'),
  1,
  'a queued command is never removed by retention');

-- ---------------------------------------------------------------------------
-- push flush contract: the flush is not a database job any more
-- ---------------------------------------------------------------------------
-- It used to hold a service-role key in Vault and POST it through `pg_net`, which put the
-- key that bypasses every policy in this schema inside the database. KB-S0-1A3 moved the
-- tick to `deploy/systemd/pd-flush.timer`; what is left here is a tombstone, no schedule,
-- no monitored job, and no secret.
select extensions.is(
  public.job_flush_push_v1() ->> 'skipped',
  'moved_to_host',
  'the in-database flush says where it went instead of calling pg_net with a stored key');

-- pg_cron is optional in the clean-room runner; hosted Supabase exercises the
-- schedule assertion, while a bare PostgreSQL run records an explicit skip.
select case when to_regclass('cron.job') is null then 'false' else 'true' end as pd_has_cron \gset
\if :pd_has_cron
select extensions.is(
  (select coalesce(string_agg(jobname, ',' order by jobname), '')
     from cron.job where jobname in ('pd_flush_push', 'pd_retention')),
  'pd_retention',
  'pg_cron no longer schedules the flush, and the jobs that stayed are untouched');
\else
select extensions.skip('pg_cron is not installed on this server', 1);
\endif
select extensions.is(
  (select count(*)::int from public.job_runs where job = 'flush_push'),
  0,
  'and nothing monitors it here, so a host timer is not reported as a stale database job');

-- Take the state rather than assume it: Supabase always has a vault schema, a bare
-- Postgres used for a migration check may not.
select (to_regclass('vault.secrets') is not null) as pd_has_vault \gset
\if :pd_has_vault
select extensions.is(
  (select count(*)::int from vault.secrets
    where name in ('pd_service_role_key', 'pd_functions_url')),
  0,
  'the service-role key and the functions URL are out of Vault');
\else
select extensions.skip('no vault schema in this database; the purge is unverifiable here', 1);
\endif

set local role authenticated;
set local request.jwt.claims = '{"sub":"11111111-1111-1111-1111-111111111111","role":"authenticated"}';

select extensions.throws_ok(
  $$select public.job_retention_v1()$$,
  '42501',
  null,
  'a signed-in parent cannot run retention');

select * from extensions.finish();

rollback;
