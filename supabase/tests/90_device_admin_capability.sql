-- 90 — device_admin is a capability with a payload, and an older server refuses only the second call
-- pgTAP: run with `supabase test db` (or tools/migrate/run-isolated.sh)
--
-- The contract under test, in the order the phone uses it:
--   1. the base report (capabilities the server has always known) lands;
--   2. the second call carrying device_admin lands with all four payload fields, and the
--      server derives owner/active/inactive from them;
--   3. a deactivation carries its time, and an owner is not reported as an active admin;
--   4. the closed list still refuses invented names, states, keys and types;
--   5. a pre-migration server (simulated by a test double with the old closed list) refuses
--      the device_admin call while its base call still lands, and the base still lands on
--      the new server afterwards.
--
-- The legacy function is a test double, not production code: the database can hold only one
-- version of rpc_report_capabilities_v1 at a time, so the old server is simulated here and
-- dropped by the rollback at the end.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(26);

-- ---------------------------------------------------------------------------
-- fixtures: one device with a published policy
-- ---------------------------------------------------------------------------
insert into auth.users (id) values
  ('90909090-9090-9090-9090-909090909090'),
  ('91919191-9191-9191-9191-919191919191');

insert into public.users (id, display_name) values
  ('90909090-9090-9090-9090-909090909090', 'Device admin parent'),
  ('91919191-9191-9191-9191-919191919191', 'Device admin device user');

insert into public.families (id, name, created_by)
values ('92929292-9292-9292-9292-929292929292', 'Device admin family',
        '90909090-9090-9090-9090-909090909090');

insert into public.family_memberships (family_id, user_id, role, status)
values ('92929292-9292-9292-9292-929292929292',
        '90909090-9090-9090-9090-909090909090', 'owner', 'active');

insert into public.devices
  (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('93939393-9393-9393-9393-939393939393',
        '92929292-9292-9292-9292-929292929292',
        '91919191-9191-9191-9191-919191919191', 'Device admin device', 'k', 'fp-90', 'active');

insert into public.policies
  (family_id, device_id, current_revision, status, created_by)
values ('92929292-9292-9292-9292-929292929292',
        '93939393-9393-9393-9393-939393939393', 1, 'published',
        '90909090-9090-9090-9090-909090909090');

update public.signing_keys set status = 'retired' where status = 'active';
insert into public.signing_keys (key_id, algorithm, public_key_pem, status)
values ('device-admin-test-key', 'Ed25519', 'test-public-key', 'active');
insert into public.policy_revisions
  (policy_id, family_id, device_id, revision, body, envelope, body_sha256,
   signature, signing_key_id, effective_from, published_by, published_at)
select p.id, p.family_id, p.device_id, 1,
       '{"rules":{"collection":{"required":["location","location_precise"]},"apps":[]}}'::jsonb,
       '{}'::jsonb, repeat('c', 64), 'test-signature', 'device-admin-test-key', now(),
       '90909090-9090-9090-9090-909090909090', now()
from public.policies p
where p.device_id = '93939393-9393-9393-9393-939393939393';

grant usage on schema extensions to authenticated;
-- pgtap functions are PUBLIC-executable by default, and a blanket execute grant
-- would error on pg_net 0.20.4 member functions owned by supabase_admin (KB-FS-CI).

-- ---------------------------------------------------------------------------
-- the pre-migration server, as a test double
-- ---------------------------------------------------------------------------
create function public._legacy_rpc_report_capabilities_v1(p_capabilities jsonb)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_device uuid := public.current_device_id();
  v_item jsonb;
  v_name text;
  v_state text;
  v_count integer := 0;
  v_known constant text[] := array[
    'location', 'location_precise', 'location_background',
    'usage_access', 'notification_access', 'accessibility', 'envelope_v2',
    'call_log', 'sms', 'sms_metadata', 'file_system'
  ];
  v_states constant text[] := array[
    'granted', 'denied', 'limited', 'unavailable', 'not_requested', 'policy_restricted'
  ];
begin
  if v_device is null then
    raise exception using errcode = 'PT403', message = 'FORBIDDEN';
  end if;
  for v_item in select * from jsonb_array_elements(p_capabilities) loop
    v_name := v_item ->> 'capability';
    v_state := v_item ->> 'state';
    if v_name is null or not (v_name = any (v_known)) then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('unknown capability: %s', coalesce(v_name, '(null)'));
    end if;
    if v_state is null or not (v_state = any (v_states)) then
      raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
        detail = format('unknown state for %s: %s', v_name, coalesce(v_state, '(null)'));
    end if;
    insert into public.device_capabilities (device_id, capability, state, checked_at)
    values (v_device, v_name, v_state, now())
    on conflict (device_id, capability) do update
      set state = excluded.state, checked_at = excluded.checked_at;
    v_count := v_count + 1;
  end loop;
  return jsonb_build_object('reported', v_count);
end;
$function$;

grant execute on function public._legacy_rpc_report_capabilities_v1(jsonb) to authenticated;

-- ---------------------------------------------------------------------------
-- 1. the base report lands before the new capability is mentioned
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"91919191-9191-9191-9191-919191919191","role":"authenticated","device_id":"93939393-9393-9393-9393-939393939393"}';

select extensions.is(
  (public.rpc_report_capabilities_v1('[
     {"capability":"location","state":"granted"},
     {"capability":"usage_access","state":"granted"}
   ]'::jsonb)) ->> 'reported',
  '2',
  'the base report lands before the new capability is sent');

-- ---------------------------------------------------------------------------
-- 2. the second call round-trips every field, and the state is derived
-- ---------------------------------------------------------------------------
select extensions.is(
  (public.rpc_report_capabilities_v1('[
     {"capability":"device_admin","state":"active","payload":{
       "isDeviceOwner":false,"adminActive":true,"hasPublishedPolicy":true,"deactivatedAt":null}}
   ]'::jsonb)) ->> 'reported',
  '1',
  'the device_admin second call lands with its payload');

reset role;
select extensions.is(
  (select state from public.device_capabilities
    where device_id = '93939393-9393-9393-9393-939393939393'
      and capability = 'device_admin'),
  'active',
  'an active admin is stored as active');
select extensions.is(
  (select payload ->> 'isDeviceOwner' from public.device_capabilities
    where device_id = '93939393-9393-9393-9393-939393939393'
      and capability = 'device_admin'),
  'false',
  'isDeviceOwner round-trips');
select extensions.is(
  (select payload ->> 'adminActive' from public.device_capabilities
    where device_id = '93939393-9393-9393-9393-939393939393'
      and capability = 'device_admin'),
  'true',
  'adminActive round-trips');
select extensions.is(
  (select payload ->> 'hasPublishedPolicy' from public.device_capabilities
    where device_id = '93939393-9393-9393-9393-939393939393'
      and capability = 'device_admin'),
  'true',
  'hasPublishedPolicy round-trips');
select extensions.ok(
  (select payload ->> 'deactivatedAt' from public.device_capabilities
    where device_id = '93939393-9393-9393-9393-939393939393'
      and capability = 'device_admin') is null,
  'a live admin reports no deactivation time');

-- ---------------------------------------------------------------------------
-- 3. a deactivation carries its time; an owner is not an active admin
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"91919191-9191-9191-9191-919191919191","role":"authenticated","device_id":"93939393-9393-9393-9393-939393939393"}';

select extensions.is(
  (public.rpc_report_capabilities_v1('[
     {"capability":"device_admin","state":"inactive","payload":{
       "isDeviceOwner":false,"adminActive":false,"hasPublishedPolicy":true,
       "deactivatedAt":"2026-12-24T05:30:00Z"}}
   ]'::jsonb)) ->> 'reported',
  '1',
  'a deactivation is reported with its time');

reset role;
select extensions.is(
  (select state from public.device_capabilities
    where device_id = '93939393-9393-9393-9393-939393939393'
      and capability = 'device_admin'),
  'inactive',
  'an inactive admin is stored as inactive');
select extensions.is(
  (select payload ->> 'adminActive' from public.device_capabilities
    where device_id = '93939393-9393-9393-9393-939393939393'
      and capability = 'device_admin'),
  'false',
  'adminActive round-trips as false');
select extensions.is(
  (select payload ->> 'deactivatedAt' from public.device_capabilities
    where device_id = '93939393-9393-9393-9393-939393939393'
      and capability = 'device_admin'),
  '2026-12-24T05:30:00Z',
  'the deactivation time round-trips verbatim');
select extensions.ok(
  (select (payload ->> 'deactivatedAt')::timestamptz
     = '2026-12-24 05:30:00+00'::timestamptz
  from public.device_capabilities
   where device_id = '93939393-9393-9393-9393-939393939393'
     and capability = 'device_admin'),
  'the deactivation time is a real timestamp, not a string the portal must re-parse');

-- The payload wins over the state field: the phone says owner, and the server must not
-- store a state the payload contradicts.
select extensions.is(
  (public.rpc_report_capabilities_v1('[
     {"capability":"device_admin","state":"active","payload":{
       "isDeviceOwner":true,"adminActive":false,"hasPublishedPolicy":true,
       "deactivatedAt":null}}
   ]'::jsonb)) ->> 'reported',
  '1',
  'an owner report lands even though the state field said active');

reset role;
select extensions.is(
  (select state from public.device_capabilities
    where device_id = '93939393-9393-9393-9393-939393939393'
      and capability = 'device_admin'),
  'owner',
  'the server derives owner from isDeviceOwner, not from the client''s state label');
select extensions.is(
  (select payload ->> 'isDeviceOwner' from public.device_capabilities
    where device_id = '93939393-9393-9393-9393-939393939393'
      and capability = 'device_admin'),
  'true',
  'isDeviceOwner round-trips true on the owner report');

-- ---------------------------------------------------------------------------
-- 4. the closed list still refuses invented names, states, keys and types
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"91919191-9191-9191-9191-919191919191","role":"authenticated","device_id":"93939393-9393-9393-9393-939393939393"}';

select extensions.throws_ok(
  $$select public.rpc_report_capabilities_v1('[{"capability":"device_admin","state":"granted","payload":{"isDeviceOwner":false,"adminActive":false,"hasPublishedPolicy":true,"deactivatedAt":null}}]'::jsonb)$$,
  'PT400', 'VALIDATION_FAILED',
  'an admin grant state is refused: device_admin has its own three states');

select extensions.throws_ok(
  $$select public.rpc_report_capabilities_v1('[{"capability":"device_admin","state":"inactive","payload":{"isDeviceOwner":false,"adminActive":false,"hasPublishedPolicy":true}}]'::jsonb)$$,
  'PT400', 'VALIDATION_FAILED',
  'a payload missing deactivatedAt is refused rather than stored as null by omission');

select extensions.throws_ok(
  $$select public.rpc_report_capabilities_v1('[{"capability":"device_admin","state":"inactive","payload":{"isDeviceOwner":"false","adminActive":false,"hasPublishedPolicy":true,"deactivatedAt":null}}]'::jsonb)$$,
  'PT400', 'VALIDATION_FAILED',
  'isDeviceOwner must be a JSON boolean, not the string "false"');

select extensions.throws_ok(
  $$select public.rpc_report_capabilities_v1('[{"capability":"device_admin","state":"active","payload":{"isDeviceOwner":false,"adminActive":true,"hasPublishedPolicy":true,"deactivatedAt":"2026-12-24T05:30:00Z"}}]'::jsonb)$$,
  'PT400', 'VALIDATION_FAILED',
  'an active admin cannot carry a deactivation time');

select extensions.throws_ok(
  $$select public.rpc_report_capabilities_v1('[{"capability":"location","state":"granted","payload":{}}]'::jsonb)$$,
  'PT400', 'VALIDATION_FAILED',
  'only device_admin carries a payload, so a stray key cannot smuggle detail into a grant');

select extensions.throws_ok(
  $$select public.rpc_report_capabilities_v1('[{"capability":"device_admin","state":"inactive","payload":{"isDeviceOwner":false,"adminActive":false,"hasPublishedPolicy":true,"deactivatedAt":"not-a-time"}}]'::jsonb)$$,
  'PT400', 'VALIDATION_FAILED',
  'a deactivation time that is not a timestamp is refused, not stored as text');

-- ---------------------------------------------------------------------------
-- 5. the old server refuses only the second call, and the base still lands
-- ---------------------------------------------------------------------------
select extensions.is(
  (public._legacy_rpc_report_capabilities_v1('[
     {"capability":"location","state":"granted"},
     {"capability":"usage_access","state":"granted"}
   ]'::jsonb)) ->> 'reported',
  '2',
  'an older server still lands the base report');

select extensions.throws_ok(
  $$select public._legacy_rpc_report_capabilities_v1('[{"capability":"device_admin","state":"active","payload":{"isDeviceOwner":false,"adminActive":true,"hasPublishedPolicy":true,"deactivatedAt":null}}]'::jsonb)$$,
  'PT400', 'VALIDATION_FAILED',
  'an older server refuses the device_admin second call and nothing else');

select extensions.is(
  (public.rpc_report_capabilities_v1('[
     {"capability":"location","state":"granted"},
     {"capability":"usage_access","state":"granted"}
   ]'::jsonb)) ->> 'reported',
  '2',
  'the base report still lands on the new server after the older one refused the new name');

reset role;
select extensions.is(
  (select state from public.device_capabilities
    where device_id = '93939393-9393-9393-9393-939393939393'
      and capability = 'device_admin'),
  'owner',
  'the refused second call did not overwrite or clear the stored admin state');

-- ---------------------------------------------------------------------------
-- 6. a parent reads the row, and the new column does not widen or narrow RLS
-- ---------------------------------------------------------------------------
set local role authenticated;
set local request.jwt.claims = '{"sub":"90909090-9090-9090-9090-909090909090","role":"authenticated"}';

select extensions.is(
  (select count(*)::int from public.device_capabilities
    where device_id = '93939393-9393-9393-9393-939393939393'),
  3,
  'the parent sees the base capabilities and the device_admin row');

select * from extensions.finish();
rollback;