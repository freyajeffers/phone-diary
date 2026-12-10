-- Device Owner expansion policy contract: additive validation for Phases 1-4.
begin;
create extension if not exists pgtap with schema extensions;
select extensions.plan(19);

insert into auth.users (id, email) values
  ('91919191-9191-9191-9191-919191919191', 'device-owner-parent@example.test'),
  ('92929292-9292-9292-9292-929292929292', null),
  ('96969696-9696-9696-9696-969696969696', null);
insert into public.users (id, display_name) values
  ('91919191-9191-9191-9191-919191919191', 'Managed Parent'),
  ('92929292-9292-9292-9292-929292929292', 'Managed Device'),
  ('96969696-9696-9696-9696-969696969696', 'Unreported Device');
insert into public.families (id, name, created_by)
values ('93939393-9393-9393-9393-939393939393', 'Managed Family', '91919191-9191-9191-9191-919191919191');
insert into public.family_memberships (family_id, user_id, role, status)
values ('93939393-9393-9393-9393-939393939393', '91919191-9191-9191-9191-919191919191', 'owner', 'active');
insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('94949494-9494-9494-9494-949494949494', '93939393-9393-9393-9393-939393939393',
        '92929292-9292-9292-9292-929292929292', 'Managed Device', 'key-managed', 'fp-managed', 'active'),
       ('95959595-9595-9595-9595-959595959595', '93939393-9393-9393-9393-939393939393',
        '96969696-9696-9696-9696-969696969696', 'Unreported Device', 'key-unreported', 'fp-unreported', 'active');
-- Inventory rows name the device batch they arrived in (R7-02).
insert into public.device_sync_proofs (family_id, device_id, batch_sha256)
values ('93939393-9393-9393-9393-939393939393',
        '94949494-9494-9494-9494-949494949494',
        encode(extensions.digest('managed-apps-fixture', 'sha256'), 'hex'));

insert into public.device_apps (device_id, package_name, label, sync_proof_id)
values
  ('94949494-9494-9494-9494-949494949494', 'com.example.bloat', 'Bloat',
        (select id from public.device_sync_proofs where device_id = '94949494-9494-9494-9494-949494949494')),
  ('94949494-9494-9494-9494-949494949494', 'com.example.study', 'Study',
        (select id from public.device_sync_proofs where device_id = '94949494-9494-9494-9494-949494949494')),
  ('94949494-9494-9494-9494-949494949494', 'com.example.vpn', 'VPN',
        (select id from public.device_sync_proofs where device_id = '94949494-9494-9494-9494-949494949494')),
  ('94949494-9494-9494-9494-949494949494', 'com.example.sync', 'Sync',
        (select id from public.device_sync_proofs where device_id = '94949494-9494-9494-9494-949494949494')),
  ('94949494-9494-9494-9494-949494949494', 'bad', 'Malformed package',
        (select id from public.device_sync_proofs where device_id = '94949494-9494-9494-9494-949494949494'));

set local role authenticated;
set local request.jwt.claims = '{"sub":"91919191-9191-9191-9191-919191919191","role":"authenticated"}';

select extensions.is(
  (public.rpc_validate_policy_v1(
    '94949494-9494-9494-9494-949494949494',
    '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},"device_owner":{"auto_update":true,"hardening_profile":"strict","lock_debugging":true,"lock_factory_reset":true,"lock_tethering":true,"enforcement_mode":"suspend","system_apps":{"restore":true,"hidden":["com.example.bloat"]},"focus_lock_task":{"enabled":true,"packages":["com.example.study"],"schedule":{"start":"08:30","end":"10:15"}},"bedtime":{"start":"22:00","end":"07:00"},"private_dns_host":"family.example.test","always_on_vpn":{"package":"com.example.vpn","lockdown":true,"allowlist":["com.example.sync"]},"frp_account_ids":["parent@example.test"]}}'::jsonb
  )) ->> 'valid', 'true', 'complete device owner policy validates');
select extensions.is(
  (public.rpc_validate_policy_v1(
    '94949494-9494-9494-9494-949494949494',
    '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}],"device_owner":{"system_apps":{"hidden":["com.example.bloat"]},"focus_lock_task":{"packages":["com.example.study"]},"always_on_vpn":{"package":"com.example.vpn","allowlist":["com.example.sync"]}}}}'::jsonb
  )) ->> 'valid', 'true', 'nested rules device owner policy validates');
select extensions.is(
  (public.rpc_validate_policy_v1(
    '94949494-9494-9494-9494-949494949494',
    '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}],"device_owner":{"system_apps":{"hidden":["com.example.absent"]}}}}'::jsonb
  )) ->> 'valid', 'false', 'nested rules device owner targets use installed inventory validation');
select extensions.is(
  (public.rpc_validate_policy_v1(
    '94949494-9494-9494-9494-949494949494',
    '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},"device_owner":{"bedtime":{"start":"22:00","end":"7pm"}}}'::jsonb
  )) ->> 'valid', 'false', 'bedtime must use strict local HH:MM values');
select extensions.is(
  (public.rpc_validate_policy_v1(
    '94949494-9494-9494-9494-949494949494',
    '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},"device_owner":{"focus_lock_task":{"enabled":true,"schedule":{"start":"08:00","end":"08:00"}}}}'::jsonb
  )) ->> 'valid', 'false', 'focus schedule cannot have an empty window');
select extensions.is(
  (public.rpc_validate_policy_v1(
    '94949494-9494-9494-9494-949494949494',
    '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},"device_owner":{"system_apps":{"hidden":["com.example.absent"]}}}'::jsonb
  )) ->> 'valid', 'false', 'installed inventory rejects a missing managed package');
select extensions.is(
  (public.rpc_validate_policy_v1(
    '95959595-9595-9595-9595-959595959595',
    '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},"device_owner":{"system_apps":{"hidden":["com.example.unknown"]}}}'::jsonb
  )) ->> 'valid', 'false', 'unreported inventory rejects a managed package until the phone reports');

select extensions.is(
  (public.rpc_validate_policy_v1(
    '94949494-9494-9494-9494-949494949494',
    '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},"device_owner":{"hardening_profile":"dangerous"}}'::jsonb
  )) ->> 'valid', 'false', 'unknown hardening profile is rejected');
select extensions.is(
  (public.rpc_validate_policy_v1(
    '94949494-9494-9494-9494-949494949494',
    '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},"device_owner":{"enforcement_mode":"disable_everything"}}'::jsonb
  )) ->> 'valid', 'false', 'unknown enforcement mode is rejected');
select extensions.is(
  (public.rpc_validate_policy_v1(
    '94949494-9494-9494-9494-949494949494',
    '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},"device_owner":{"private_dns_host":"https://1.1.1.1/dns-query"}}'::jsonb
  )) ->> 'valid', 'false', 'DNS URLs and IP literals are rejected');
select extensions.is(
  (public.rpc_validate_policy_v1(
    '94949494-9494-9494-9494-949494949494',
    '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},"device_owner":{"frp_account_ids":["not-an-email"]}}'::jsonb
  )) ->> 'valid', 'false', 'invalid FRP account identifiers are rejected');
select extensions.is(
  (public.rpc_validate_policy_v1(
    '94949494-9494-9494-9494-949494949494',
    '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},"device_owner":{"always_on_vpn":{"package":"not-a-package","lockdown":true}}}'::jsonb
  )) ->> 'valid', 'false', 'invalid VPN package names are rejected');
select extensions.is(
  (public.rpc_validate_policy_v1(
    '94949494-9494-9494-9494-949494949494',
    '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},"device_owner":{"focus_lock_task":{"enabled":true,"packages":["bad"]}}}'::jsonb
  )) ->> 'valid', 'false', 'invalid focus packages are rejected');
select extensions.is(
  (public.rpc_validate_policy_v1(
    '94949494-9494-9494-9494-949494949494',
    '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},"device_owner":{"system_apps":{"hidden":["bad"]}}}'::jsonb
  )) ->> 'valid', 'false', 'invalid hidden package names are rejected');
select extensions.is(
  (public.rpc_validate_policy_v1(
    '94949494-9494-9494-9494-949494949494',
    '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},"device_owner":{"frp_account_ids":[]}}'::jsonb
  )) ->> 'valid', 'true', 'empty FRP account list is allowed to clear FRP');
select extensions.is(
  (public.rpc_validate_policy_v1(
    '94949494-9494-9494-9494-949494949494',
    '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},"device_owner":{"auto_update":false,"hardening_profile":"dev","enforcement_mode":"overlay"}}'::jsonb
  )) ->> 'valid', 'true', 'safe development policy validates');

select extensions.is(
  (public.rpc_validate_policy_v1(
    '94949494-9494-9494-9494-949494949494',
    '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},"device_owner":{"lock_tethering":"yes"}}'::jsonb
  )) ->> 'valid', 'false', 'tethering lock must be boolean');

select extensions.is(
  (public.rpc_validate_policy_v1(
    '94949494-9494-9494-9494-949494949494',
    '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},"device_owner":{"auto_update":{"enabled":false,"repo_url":"https://fdroid.freyajeffers.rocks/repo/","curated_pkgs":["com.example.study"]},"enforcement_mode":"hybrid","system_apps":{"allow":["com.example.sync"],"hide":["com.example.bloat"]},"focus_lock_task":{"enabled":true,"allow_packages":["com.example.study"]},"always_on_vpn":{"package":"com.example.vpn","lockdown":true,"exempt":["com.example.sync"]}}}'::jsonb
  )) ->> 'valid', 'true', 'roadmap aliases and hybrid enforcement validate');

select extensions.is(
  (public.rpc_validate_policy_v1(
    '94949494-9494-9494-9494-949494949494',
    '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},"device_owner":{"system_apps":{"allow":["bad"]}}}'::jsonb
  )) ->> 'valid', 'false', 'invalid allowed system package names are rejected');

rollback;
