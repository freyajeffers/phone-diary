-- 92 — Column-level SELECT hardening on push_endpoints, restore_authorizations,
--      and devices: sensitive columns are withheld from `authenticated` while
--      explicitly projected operational columns remain readable under RLS.
-- pgTAP: run with `supabase test db` (or tools/migrate/run-isolated.sh)

begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(8);

-- 1. push_endpoints: secrets withheld, operational columns allowed
select extensions.ok(
  not has_column_privilege('authenticated', 'public.push_endpoints', 'auth_secret', 'SELECT'),
  'authenticated cannot select push_endpoints.auth_secret');

select extensions.ok(
  not has_column_privilege('authenticated', 'public.push_endpoints', 'p256dh', 'SELECT'),
  'authenticated cannot select push_endpoints.p256dh');

select extensions.ok(
  not has_column_privilege('authenticated', 'public.push_endpoints', 'auth', 'SELECT'),
  'authenticated cannot select push_endpoints.auth');

select extensions.ok(
  has_column_privilege('authenticated', 'public.push_endpoints', 'endpoint', 'SELECT'),
  'authenticated retains select on push_endpoints.endpoint (gated by RLS)');

-- 2. restore_authorizations: code_hash withheld, metadata allowed
select extensions.ok(
  not has_column_privilege('authenticated', 'public.restore_authorizations', 'code_hash', 'SELECT'),
  'authenticated cannot select restore_authorizations.code_hash');

select extensions.ok(
  has_column_privilege('authenticated', 'public.restore_authorizations', 'expires_at', 'SELECT'),
  'authenticated retains select on restore_authorizations.expires_at');

-- 3. devices: comms_salt_label withheld, portal columns allowed
select extensions.ok(
  not has_column_privilege('authenticated', 'public.devices', 'comms_salt_label', 'SELECT'),
  'authenticated cannot select devices.comms_salt_label');

select extensions.ok(
  has_column_privilege('authenticated', 'public.devices', 'nickname', 'SELECT'),
  'authenticated retains select on devices.nickname');

select * from extensions.finish();
rollback;
