-- 47 — push endpoints must not point inside the network
-- pgTAP: run with `npx supabase test db`
--
-- An https:// prefix is not enough: https://169.254.169.254 is the cloud
-- metadata service, and the Edge Function would happily POST there. The
-- delivery path now validates too, but refusing the registration earlier
-- means a bad endpoint never reaches a device or a dispatch job.
begin;

create extension if not exists pgtap with schema extensions;
select extensions.plan(6);

insert into auth.users (id)
values ('55111111-1111-1111-1111-111111111111');

insert into public.users (id, display_name)
values ('55111111-1111-1111-1111-111111111111', 'Push device');

insert into public.families (id, name, created_by)
values ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'Push family',
        '55111111-1111-1111-1111-111111111111');

insert into public.devices (id, family_id, user_id, nickname, public_key_pem,
                            key_fingerprint, enrollment_state)
values ('cccccccc-cccc-cccc-cccc-cccccccccccc', 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb',
        '55111111-1111-1111-1111-111111111111', 'Phone', 'key', 'fp', 'active');

set local role authenticated;
set local request.jwt.claims = '{"sub":"55111111-1111-1111-1111-111111111111","role":"authenticated","is_anonymous":true}';

select extensions.throws_ok(
  $$select public.rpc_register_push_v1('ntfy', 'https://169.254.169.254/latest/meta-data/', null, null, null)$$,
  'PT400', null, 'cloud metadata address is refused');

select extensions.throws_ok(
  $$select public.rpc_register_push_v1('ntfy', 'https://127.0.0.1/ntfy', null, null, null)$$,
  'PT400', null, 'loopback address is refused');

select extensions.throws_ok(
  $$select public.rpc_register_push_v1('ntfy', 'https://10.0.0.5/ntfy', null, null, null)$$,
  'PT400', null, 'private 10/8 address is refused');

select extensions.throws_ok(
  $$select public.rpc_register_push_v1('ntfy', 'https://192.168.1.5/ntfy', null, null, null)$$,
  'PT400', null, 'private 192.168/16 address is refused');

select extensions.throws_ok(
  $$select public.rpc_register_push_v1('ntfy', 'https://[fd00::1]/ntfy', null, null, null)$$,
  'PT400', null, 'IPv6 unique-local address is refused');

select extensions.is(
  public.rpc_register_push_v1(
    'ntfy', 'https://ntfy.sh/up_private_topic_123', null, null, null) ->> 'ok',
  'true',
  'a public HTTPS endpoint still registers');

rollback;
