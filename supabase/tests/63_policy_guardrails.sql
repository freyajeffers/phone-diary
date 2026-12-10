-- Phase 12 policy guardrails: the browser bundle, the wireless floor and the update policy.
--
-- Each assertion asks the same question the portal asks before publishing — "is this document
-- one the phone could apply as written" — and the answers are shape codes, not prose, because
-- the portal renders them beside the field they came from.
begin;
create extension if not exists pgtap with schema extensions;
select extensions.plan(20);

insert into auth.users (id, email) values
  ('a1a1a1a1-a1a1-a1a1-a1a1-a1a1a1a1a1a1', 'guardrails-parent@example.test'),
  ('a2a2a2a2-a2a2-a2a2-a2a2-a2a2a2a2a2a2', null);
insert into public.users (id, display_name) values
  ('a1a1a1a1-a1a1-a1a1-a1a1-a1a1a1a1a1a1', 'Guardrails Parent'),
  ('a2a2a2a2-a2a2-a2a2-a2a2-a2a2a2a2a2a2', 'Guardrails Device');
insert into public.families (id, name, created_by)
values ('a3a3a3a3-a3a3-a3a3-a3a3-a3a3a3a3a3a3', 'Guardrails Family', 'a1a1a1a1-a1a1-a1a1-a1a1-a1a1a1a1a1a1');
insert into public.family_memberships (family_id, user_id, role, status)
values ('a3a3a3a3-a3a3-a3a3-a3a3-a3a3a3a3a3a3', 'a1a1a1a1-a1a1-a1a1-a1a1-a1a1a1a1a1a1', 'owner', 'active');
insert into public.devices (id, family_id, user_id, nickname, public_key_pem, key_fingerprint, enrollment_state)
values ('a4a4a4a4-a4a4-a4a4-a4a4-a4a4a4a4a4a4', 'a3a3a3a3-a3a3-a3a3-a3a3-a3a3a3a3a3a3',
        'a2a2a2a2-a2a2-a2a2-a2a2-a2a2a2a2a2a2', 'Guardrails Device', 'key-g', 'fp-g', 'active');
-- No device_apps rows: the guardrails deliberately do not consult the inventory, and this
-- fixture proves it rather than leaving it to a comment.
set local role authenticated;
set local request.jwt.claims = '{"sub":"a1a1a1a1-a1a1-a1a1-a1a1-a1a1a1a1a1a1","role":"authenticated"}';

-- A complete, valid document, including the browser package that is not installed: the
-- restriction persists for a browser installed later, so it must not be rejected here.
select extensions.is(
  (public.rpc_validate_policy_v1(
    'a4a4a4a4-a4a4-a4a4-a4a4-a4a4a4a4a4a4',
    '{"rules":{"apps":[],"exceptions":[{"kind":"emergency_calling"}]},"device_owner":{
      "browser_policy":{"enabled":true,"packages":["com.android.chrome","com.brave.browser"],"safe_search":true,"youtube_restricted":true},
      "network_guardrails":{"min_wifi_security":"personal","wifi_ssid_allowlist":["Home Wi-Fi","School"],"lock_wifi_config":true,"lock_airplane_mode":true,"lock_data_roaming":true,"lock_mobile_network_config":true,"lock_location_config":true},
      "os_update":{"mode":"windowed","window":{"start":"02:00","end":"04:00"},"stale_after_days":21}}}'::jsonb
  )) ->> 'valid', 'true', 'the three Phase 12 blocks validate together');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"browser_policy":{"packages":["com.android.chrome"]}}}'::jsonb
  ), '[]'::jsonb, 'a browser installed later is accepted without an inventory row');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"browser_policy":{"enabled":true}}}'::jsonb
  ), '[]'::jsonb, 'an empty browser block is a valid "block the defaults" control');

select extensions.is(
  public.policy_device_owner_issues('{"device_owner":{"browser_policy":true}}'::jsonb) -> 0 ->> 'code',
  'NOT_OBJECT', 'a boolean where the browser block belongs is refused');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"browser_policy":{"packages":["not a package"]}}}'::jsonb
  ) -> 0 ->> 'code', 'INVALID_PACKAGE', 'browser package targets keep the package shape');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"browser_policy":{"packages":["com.a.1","com.a.2","com.a.3","com.a.4","com.a.5","com.a.6","com.a.7","com.a.8","com.a.9"]}}}'::jsonb
  ) -> 0 ->> 'code', 'TOO_MANY', 'at most eight browsers can carry one bundle');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"browser_policy":{"safe_search":"yes"}}}'::jsonb
  ) -> 0 ->> 'code', 'NOT_BOOLEAN', 'a browser switch is a boolean, not a word');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"network_guardrails":{"min_wifi_security":"wep"}}}'::jsonb
  ) -> 0 ->> 'code', 'UNKNOWN_WIFI_SECURITY', 'the Wi-Fi floor is one of the three platform values');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"network_guardrails":{"wifi_ssid_allowlist":["Home","this network name is far too long to be a real ssid"]}}}'::jsonb
  ) -> 0 ->> 'code', 'INVALID_SSID', 'a network name longer than 32 characters is refused');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"network_guardrails":{"ssids":["Home"]}}}'::jsonb
  ), '[]'::jsonb, 'the legacy ssids key is validated like the allowlist');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"network_guardrails":{"wifi_ssid_allowlist":["1","2","3","4","5","6","7","8","9"]}}}'::jsonb
  ) -> 0 ->> 'code', 'TOO_MANY', 'at most eight networks can be allowlisted');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"network_guardrails":{"lock_airplane_mode":"true"}}}'::jsonb
  ) -> 0 ->> 'code', 'NOT_BOOLEAN', 'a network lock is a boolean, not the string "true"');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"network_guardrails":{"lock_wifi_config":true,"lock_airplane_mode":false,"lock_data_roaming":true,"lock_mobile_network_config":false,"lock_location_config":true}}}'::jsonb
  ), '[]'::jsonb, 'the five cellular and Wi-Fi locks accept booleans');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"os_update":{"mode":"weekly"}}}'::jsonb
  ) -> 0 ->> 'code', 'UNKNOWN_UPDATE_MODE', 'an update mode is automatic, windowed or freeze');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"os_update":{"stale_after_days":0}}}'::jsonb
  ) -> 0 ->> 'code', 'OUT_OF_RANGE', 'a staleness allowance under one day is refused');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"os_update":{"stale_after_days":91}}}'::jsonb
  ) -> 0 ->> 'code', 'OUT_OF_RANGE', 'a staleness allowance over ninety days is refused');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"os_update":{"stale_after_days":"soon"}}}'::jsonb
  ) -> 0 ->> 'code', 'OUT_OF_RANGE', 'a staleness allowance must be a number');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"os_update":{"mode":"windowed","window":{"start":"02:15","end":"04:00"}}}}'::jsonb
  ) -> 0 ->> 'code', 'WINDOW_NOT_ON_HALF_HOUR', 'the platform only takes a window on the half hour');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"os_update":{"mode":"windowed","window":{"start":"03:00","end":"03:00"}}}}'::jsonb
  ) -> 0 ->> 'code', 'INVALID_WINDOW', 'a zero-length install window is refused');

select extensions.is(
  public.policy_device_owner_issues(
    '{"device_owner":{"os_update":{"mode":"windowed","window":{"start":"23:30","end":"01:30"}}}}'::jsonb
  ), '[]'::jsonb, 'an overnight install window is a window, not a mistake');

select * from extensions.finish();
rollback;
