begin;
create extension if not exists pgtap with schema extensions;
select extensions.plan(10);

insert into public.users(id, display_name)
values ('b2000000-0000-0000-0000-000000000001', 'Synthetic');
insert into public.families(id, name, created_by, timezone)
values ('b2100000-0000-0000-0000-000000000001', 'Nonce', 'b2000000-0000-0000-0000-000000000001', 'UTC');
insert into public.devices(
  id, family_id, user_id, nickname, public_key_pem, key_fingerprint, install_id,
  enrollment_state, device_key_algorithm
) values (
  'b2200000-0000-0000-0000-000000000001',
  'b2100000-0000-0000-0000-000000000001',
  'b2000000-0000-0000-0000-000000000001',
  'Device', 'key', 'fp', 'install-active', 'active', 'Ed25519'
);

set local role service_role;
select extensions.ok(
  (select relrowsecurity from pg_class where oid = 'public.device_session_nonces'::regclass),
  'RLS enabled'
);
select extensions.ok(
  not exists (select 1 from pg_policies where schemaname = 'public' and tablename = 'device_session_nonces'),
  'nonce table has zero policies'
);
select extensions.ok(
  has_function_privilege('authenticated', 'public.rpc_claim_device_session_nonce_v1(uuid,text,text,integer)', 'EXECUTE') = false,
  'client cannot execute claim RPC'
);
select extensions.ok(
  has_function_privilege('service_role', 'public.rpc_claim_device_session_nonce_v1(uuid,text,text,integer)', 'EXECUTE'),
  'service role executes claim RPC'
);
select extensions.is(
  (select count(*) from public.device_session_nonces), 0::bigint, 'nonce table starts empty'
);
select extensions.is(
  (select user_id from public.rpc_claim_device_session_nonce_v1(
    'b2200000-0000-0000-0000-000000000001', 'install-active', 'nonce-a'
  )),
  'b2000000-0000-0000-0000-000000000001'::uuid,
  'claim returns user id'
);
select extensions.is(
  (select public_key_pem from public.rpc_claim_device_session_nonce_v1(
    'b2200000-0000-0000-0000-000000000001', 'install-active', 'nonce-b'
  )), 'key', 'claim returns public key'
);
select extensions.is(
  (select device_key_algorithm from public.rpc_claim_device_session_nonce_v1(
    'b2200000-0000-0000-0000-000000000001', 'install-active', 'nonce-c'
  )), 'Ed25519', 'claim returns key algorithm'
);
select extensions.ok(
  exists (select 1 from pg_indexes where indexname = 'device_session_nonces_expiry_idx'),
  'expiry index exists'
);
select extensions.is(
  (select count(*) from public.device_session_nonces where device_id = 'b2200000-0000-0000-0000-000000000001'),
  3::bigint, 'claims insert one row per nonce'
);
select * from extensions.finish();
rollback;
