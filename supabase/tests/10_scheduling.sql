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
grant execute on all functions in schema extensions to authenticated;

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
-- push flush contract
-- ---------------------------------------------------------------------------
-- Take the invariant rather than assume an empty world: cancel anything queued
-- so "nothing pending" is a real state inside this transaction.
update public.commands set state = 'cancelled' where state = 'queued';

select extensions.is(
  public.job_flush_push_v1() ->> 'skipped',
  'nothing_pending',
  'with nothing collectable the flush skips the HTTP call entirely');

insert into public.commands (family_id, device_id, kind, expires_at, state)
values ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'dddddddd-0000-0000-0000-000000000001',
        'pause', now() + interval '1 hour', 'queued');

insert into public.push_endpoints (device_id, family_id, distributor, endpoint)
values ('dddddddd-0000-0000-0000-000000000001', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
        'ntfy', 'https://ntfy.sh/up_v2_retention')
on conflict (device_id) do update set status = 'active';

-- Take the state rather than assume it: a developer's local stack may have the
-- Vault secrets configured (as this one did, which broke the first version of
-- this test). Removing them inside the transaction makes the unconfigured
-- branch deterministic, and the rollback restores them.
do $$
begin
  if to_regclass('vault.secrets') is not null then
    delete from vault.secrets where name in ('pd_functions_url', 'pd_service_role_key');
  end if;
end;
$$;

-- No Vault secrets now, so the job must report the reason instead of failing.
-- On a server without Vault at all the job stops one branch earlier, and says
-- so — the reason matters more than which one it is.
select extensions.is(
  public.job_flush_push_v1() ->> 'skipped',
  case when to_regclass('vault.decrypted_secrets') is null
       then 'vault_unavailable' else 'not_configured' end,
  'a due device with no Vault configuration reports why it did not send');

select extensions.is(
  (public.job_flush_push_v1() ->> 'due')::int >= 1,
  true,
  'the skipped report still says how much work was waiting');

-- ---------------------------------------------------------------------------
-- scheduling and privileges
-- ---------------------------------------------------------------------------
-- pg_cron is a platform service: a bare PostgreSQL has no cron.job, and the
-- migration skips its schedule blocks there. The assertion below is about the
-- hosted schedule, so it reports a skip instead of failing the suite on a
-- server that never had pg_cron to begin with.
select case when to_regclass('cron.job') is null then 'false' else 'true' end as pd_has_cron \gset
\if :pd_has_cron
select extensions.is(
  (select count(*)::int from cron.job where jobname in ('pd_flush_push', 'pd_retention')),
  2,
  'both jobs are registered with pg_cron');
\else
select extensions.skip('pg_cron is not installed on this server', 1);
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
